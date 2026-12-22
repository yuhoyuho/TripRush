#!/usr/bin/env python3
"""Phase 5 performance campaign (PROJECT_PLAN 9.1-9.5, 11 Phase 5).

Configuration under test: the chosen structure with the 6.1 target combination ("target"):
  comparison group 4 (cg4: target HTTP 25/50/425ms, per-operation circuit breaker, shared bulkhead 12), sequential
  (Phase 4 decision), detail cache ON (CACHE_POLICY candidate 5m / 10,000), retry OFF, deadlines from 6.1:
  detail overall 1000ms, price re-check overall 850ms, supplier stage 550ms, stay 200ms, review 150ms, reserve 100ms.
Same environment, seed, ID order, query and R = 110 req/s as Phases 1-4. Prometheus and Grafana run in the stack.

Scenarios (9.2), shapes from perf/k6/phase5.js, 60s warm-up at R before each:
  normal    detail R for 180s, normal supplier                              Normal Load Test (target combination)
  latency   detail R, supplier answers after 2s from the measure start      Supplier Latency Test (target combination)
  stress    detail R -> 1.5R -> 2R, 60s each                                Stress Test
  spike     detail R 60s -> 3R 15s -> R 105s (last 60s = tail)              Spike Test
  recheck   price re-check R: 503 60s -> normal 60s -> 503 60s              Recovery Test (re-check, from Phase 2)
  mix       detail 0.8R + re-check 0.2R, same fault timeline               Recovery Test (shared bulkhead 80:20)
Each x 3 repetitions; the scenario order rotates per repetition; the app is recreated per run (circuits CLOSED,
empty cache, bulkhead full).

Validity (fixed before running; README "유효성 규칙"):
  all       AC power and Low Power Mode off, 1-min load <= 6 at start; k6 exit 0; contract checks 100% in every
            measured scenario; measure-start snapshot within 1s; fault actions within 1s; circuits CLOSED at the
            measure start; resources idle within 30s after k6 (supplier leases 0, bulkhead full, Hikari active 0,
            Tomcat busy <= 1); Prometheus scraped the app (up == 1) during the measure window.
  steady    normal, latency, recheck, mix: drops 0 and achieved start rate >= 98% in every measured scenario.
  shaped    stress, spike: drops 0 and >= 98% in the first stage (s1 / base) only, so the generator demonstrably
            reached R; later-stage drops are recorded as limit observations (9.1). A drop in any stage while the k6
            VU peak reached maxVUs marks the run generator_limited (drops are then the generator's, not the app's).

Usage: python3 perf/performance.py [--reps 3] [--only normal,stress] [--resume] [--smoke DIR]
"""
import argparse
import datetime as dt
import json
import os
import resource
import statistics
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path

import baseline as bl
import resilience as rs

ROOT = bl.ROOT
EVIDENCE = ROOT / "docs" / "experiments" / "phase5"
RUNS = EVIDENCE / "runs"
PROMETHEUS = "http://localhost:19090"
GRAFANA = "http://localhost:13000"
RATE = 110
WARMUP = 60
DURATION = 180
DRAIN_LIMIT_S = 30
SCENARIOS = ("normal", "latency", "stress", "spike", "recheck", "mix")
MODE = {"normal": "steady", "latency": "steady", "stress": "stress", "spike": "spike", "recheck": "recheck",
        "mix": "mix"}
# Measured k6 scenarios with (offset after warm-up, seconds, rate factor).
STAGES = {
    "steady": {"measure": (0, 180, 1.0)},
    "stress": {"s1": (0, 60, 1.0), "s2": (60, 60, 1.5), "s3": (120, 60, 2.0)},
    "spike": {"base": (0, 60, 1.0), "spike": (60, 15, 3.0), "post": (75, 45, 1.0), "tail": (120, 60, 1.0)},
    "recheck": {"measure": (0, 180, 1.0)},
    "mix": {"measure_detail": (0, 180, 0.8), "measure_recheck": (0, 180, 0.2)},
}
FIRST_STAGE = {"stress": "s1", "spike": "base"}
K6_FAULT = {"normal": "none", "latency": "latency", "stress": "none", "spike": "none", "recheck": "recovery",
            "mix": "recovery"}
TARGET_ENV = {"TRIPRUSH_PERF_PROFILE": "cg4", "TRIPRUSH_PERF_CACHE_ENABLED": "true",
              "TRIPRUSH_PERF_DETAIL_OVERALL": "1000ms", "TRIPRUSH_PERF_PRICE_CHECK_OVERALL": "850ms",
              "TRIPRUSH_PERF_SUPPLIER_STAGE": "550ms", "TRIPRUSH_PERF_REVIEW_DELAY": "0ms"}
SUPPLIER_ANY = "/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/(offers|price-check)"
DETAIL_OUTCOMES = ("offers_available", "offers_sold_out", "offers_unknown", "reviews_unavailable", "status_200",
                   "status_503_stay", "status_other")
RECHECK_OUTCOMES = ("recheck_confirmed", "recheck_price_changed", "recheck_sold_out", "recheck_price_check_unavailable",
                    "recheck_stay_not_found", "recheck_stay_data_unavailable", "recheck_invalid", "recheck_other")

# Fixed judgement rules (README "판정 규칙").
SATURATION = {"cpu_mean": 0.85, "tomcat_share": 0.9, "pending_share": 0.2, "bulkhead_empty_share": 0.2}
SAMPLE_INTERVAL_S = 2
MIN_SAMPLE_SHARE = 0.8  # fewer resource samples in any stage make the run invalid
SPIKE_TAIL = {"p95_factor": 2.0, "p95_slack_ms": 100.0, "busy_slack": 2, "pending_share_slack": 0.05}


# ---------------------------------------------------------------------------------------------------- faults

def fault_mapping(kind):
    if kind == "latency":
        return rs.fault_mapping("latency")          # offers only: the detail-path latency fault of Phase 2
    if kind == "fail503":
        return {"priority": 1, "request": {"method": "ANY", "urlPathPattern": SUPPLIER_ANY},
                "response": {"status": 503}, "metadata": {"triprush-fault": "fail503-any"}}
    raise ValueError(kind)


def timeline(scenario):
    if scenario == "latency":
        return [(WARMUP, "latency")]
    if scenario in ("recheck", "mix"):
        return [(WARMUP, "fail503"), (WARMUP + 60, "clear"), (WARMUP + 120, "fail503")]
    return []


class FaultScheduler(threading.Thread):
    def __init__(self, scenario, started):
        super().__init__(daemon=True)
        self.plan = timeline(scenario)
        self.started = started
        self.events = []
        self.stop_event = threading.Event()

    def run(self):
        for offset, action in self.plan:
            if self.stop_event.wait(max(0.0, self.started + offset - time.time())):
                return
            self.events.append(rs.fault_event(self.started, offset, action, lambda: rs.clear_faults()
                                              if action == "clear"
                                              else rs.wiremock("POST", "/mappings", fault_mapping(action))))

    def finish(self):
        self.stop_event.set()
        self.join(timeout=5)
        return self.events


# ---------------------------------------------------------------------------------------------------- metrics

def counters():
    m = bl.scrape()
    return {
        "attempts": rs.series(m, "triprush_supplier_http_attempts_total", ("operation", "result")),
        "rejections": rs.series(m, "triprush_supplier_resilience_rejections_total", ("operation", "reason")),
        "transitions": rs.series(m, "triprush_supplier_circuit_transitions_total", ("operation", "from", "to")),
        "detail_responses": rs.series(m, "triprush_detail_responses_total", ("result", "offers", "reviews")),
        "price_check_results": rs.series(m, "triprush_price_check_results_total", ("result",)),
        "server_requests": rs.series(m, "http_server_requests_seconds_count", ("uri", "status")),
        "cache_gets": rs.series(m, "cache_gets_total", ("cache", "result")),
        "catalog_loads": rs.series(m, "triprush_catalog_stay_loads_total", ("result",)),
        "gc_pause": {"count": bl.value(m, "jvm_gc_pause_seconds_count"),
                     "seconds": bl.value(m, "jvm_gc_pause_seconds_sum")},
        "mysql_com_select": bl.mysql_com_select(),
    }


def gauges(m):
    g = rs.gauges(m)
    g["circuit_recheck"] = rs.optional(m, "triprush_supplier_circuit_state", operation="recheck")
    g["heap_used"] = bl.value(m, "jvm_memory_used_bytes", area="heap")
    g["system_cpu"] = bl.value(m, "system_cpu_usage")
    return g


class Sampler(rs.Sampler):
    def run(self):
        while not self.stop_event.is_set():
            try:
                self.samples.append(dict(t=round(time.time(), 1), **gauges(bl.scrape())))
            except OSError as error:
                self.samples.append({"t": round(time.time(), 1), "error": type(error).__name__})
            self.stop_event.wait(SAMPLE_INTERVAL_S)


class Snapshot(threading.Thread):
    def __init__(self, at):
        super().__init__(daemon=True)
        self.at = at
        self.value = None
        self.taken_at = None

    def run(self):
        time.sleep(max(0.0, self.at - time.time()))
        self.taken_at = time.time()
        self.value = counters()


def drain(k6_finished):
    deadline = time.time() + DRAIN_LIMIT_S
    last = None
    while time.time() < deadline:
        try:
            g = gauges(bl.scrape())
        except OSError:
            time.sleep(0.2)
            continue
        last = g
        # The scrape itself occupies one Tomcat thread.
        idle = (g["supplier_pool_leased"] == 0
                and (g["bulkhead_available"] is None or g["bulkhead_available"] == g["bulkhead_max"])
                and g["hikari_active"] == 0 and g["tomcat_busy"] <= 1)
        if idle:
            return {"idle": True, "seconds_after_k6": round(time.time() - k6_finished, 2), "state": g}
        time.sleep(0.2)
    return {"idle": False, "seconds_after_k6": None, "state": last}


def window_stats(samples, start, end):
    """Saturation of one stage window from the 2s samples."""
    w = [s for s in samples if "error" not in s and start <= s["t"] < end]
    if not w:
        return {"samples": 0}
    share = lambda f: round(sum(1 for s in w if f(s)) / len(w), 3)
    busy = [s["tomcat_busy"] for s in w]
    bulk = [s for s in w if s["bulkhead_available"] is not None]
    return {
        "samples": len(w),
        "process_cpu_mean": round(statistics.fmean(s["process_cpu"] for s in w), 3),
        "process_cpu_peak": round(max(s["process_cpu"] for s in w), 3),
        "system_cpu_mean": round(statistics.fmean(s["system_cpu"] for s in w), 3),
        "tomcat_busy_median": statistics.median(busy), "tomcat_busy_peak": max(busy),
        "tomcat_busy_share_of_max_peak": round(max(s["tomcat_busy"] / s["tomcat_max"] for s in w if s["tomcat_max"]), 3),
        "hikari_active_peak": max(s["hikari_active"] for s in w),
        "hikari_pending_share": share(lambda s: s["hikari_pending"] > 0),
        "supplier_pool_leased_peak": max(s["supplier_pool_leased"] for s in w),
        "supplier_pool_pending_share": share(lambda s: s["supplier_pool_pending"] > 0),
        "bulkhead_min_available": min((s["bulkhead_available"] for s in bulk), default=None),
        "bulkhead_empty_share": round(sum(1 for s in bulk if s["bulkhead_available"] == 0) / len(bulk), 3) if bulk else None,
        "jvm_live_threads_peak": max(s["jvm_live_threads"] for s in w),
        "heap_used_peak_mb": round(max(s["heap_used"] for s in w) / 2 ** 20, 1),
    }


def enough_samples(stats, seconds):
    """At least MIN_SAMPLE_SHARE of the samples a stage of this length should have."""
    return stats["samples"] >= MIN_SAMPLE_SHARE * seconds / SAMPLE_INTERVAL_S


def saturated(stats):
    """Resources over the fixed saturation thresholds in one stage window. A window without samples is unknown, so it
    is never reported as stable."""
    if not stats["samples"]:
        return ["no_samples"]
    out = []
    if stats["process_cpu_mean"] >= SATURATION["cpu_mean"]:
        out.append("app_cpu")
    if stats["tomcat_busy_share_of_max_peak"] >= SATURATION["tomcat_share"]:
        out.append("tomcat_threads")
    if stats["hikari_pending_share"] >= SATURATION["pending_share"]:
        out.append("db_pool")
    if stats["supplier_pool_pending_share"] >= SATURATION["pending_share"]:
        out.append("supplier_pool")
    if (stats["bulkhead_empty_share"] or 0) >= SATURATION["bulkhead_empty_share"]:
        out.append("bulkhead")
    return out


# ---------------------------------------------------------------------------------------------------- k6 views

def stage_view(summary, name, seconds, target_rate):
    metrics = summary["metrics"]
    m = lambda metric: metrics.get(f"{metric}{{scenario:{name}}}") or {}
    duration_ms = m("http_req_duration")
    iterations = m("iterations").get("count", 0)
    view = {
        "target_rate": round(target_rate), "planned": round(target_rate) * seconds,
        "started": iterations, "dropped": m("dropped_iterations").get("count", 0),
        "achieved_rate": round(iterations / seconds, 2),
        "completed_requests": m("http_reqs").get("count", 0),
        "failed_rate": m("http_req_failed").get("value", m("http_req_failed").get("rate", 0)) or 0,
        "checks_rate": m("checks").get("value", m("checks").get("rate", 0)),
        "partial_rate": m("partial_responses").get("value"),
        "p50_ms": duration_ms.get("med"), "p90_ms": duration_ms.get("p(90)"), "p95_ms": duration_ms.get("p(95)"),
        "p99_ms": duration_ms.get("p(99)"), "max_ms": duration_ms.get("max"),
    }
    for outcome in DETAIL_OUTCOMES + RECHECK_OUTCOMES:
        view[outcome] = m(outcome).get("count", 0)
    return view


def denominators(view, kind):
    """9.4 ratios with started requests (k6 iterations) as the denominator; None when a denominator is 0."""
    started = view["started"]
    ratio = lambda n, d: round(n / d, 6) if d else None
    common = {"denominator_started": started, "dropped_of_planned": ratio(view["dropped"], view["planned"])}
    if kind == "detail":
        return dict(common,
                    http_success_rate=ratio(view["status_200"], started),
                    http_failure_rate=ratio(started - view["status_200"], started),
                    partial_rate_of_200=None if view["partial_rate"] is None else round(view["partial_rate"], 6),
                    offer_state_known_rate=ratio(view["offers_available"] + view["offers_sold_out"], started),
                    valid_price_rate=ratio(view["offers_available"], started))
    return dict(common, **{f"{k}_rate": ratio(view[k], started) for k in RECHECK_OUTCOMES})


def stage_kind(scenario, stage):
    return "recheck" if scenario == "recheck" or stage == "measure_recheck" else "detail"


# ---------------------------------------------------------------------------------------------------- prometheus

def prom(path, **params):
    url = f"{PROMETHEUS}{path}?{urllib.parse.urlencode(params)}"
    with urllib.request.urlopen(url, timeout=10) as response:
        return json.loads(response.read().decode())


PROM_QUERIES = {
    "up": "up{job='triprush'}",
    "detail_p95_s": "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri='/stays/{stayId}/detail'}[30s])))",
    "recheck_p95_s": "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri='/stays/{stayId}/price-check'}[30s])))",
    "requests_per_s": "sum by (uri) (rate(http_server_requests_seconds_count{uri=~'/stays/.*'}[30s]))",
    "circuit_state": "triprush_supplier_circuit_state",
    "bulkhead_available": "triprush_supplier_bulkhead_available",
    "tomcat_busy": "tomcat_threads_busy_threads",
    "process_cpu": "process_cpu_usage",
}


def prometheus_window(start, end):
    """Server-side series of one run (Prometheus collected the app; closes the ADR-0005 Phase 5 limit)."""
    out = {}
    for key, query in PROM_QUERIES.items():
        try:
            out[key] = prom("/api/v1/query_range", query=query, start=f"{start:.0f}", end=f"{end:.0f}", step="5")
        except OSError as error:
            out[key] = {"status": "error", "error": type(error).__name__}
    return out


def prometheus_up(window):
    data = window.get("up", {})
    if data.get("status") != "success":
        return False, 0
    values = [float(v) for series in data["data"]["result"] for _, v in series["values"]]
    return bool(values) and all(v == 1.0 for v in values), len(values)


def grafana_check(start, end):
    """Grafana health, the provisioned dashboard and every panel query through Grafana's datasource proxy."""
    def call(path, payload=None):
        data = None if payload is None else json.dumps(payload).encode()
        req = urllib.request.Request(GRAFANA + path, data=data, method="POST" if data else "GET",
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=15) as response:
            return json.loads(response.read().decode())

    health = call("/api/health")
    board = call("/api/dashboards/uid/triprush-phase5")["dashboard"]
    panels = []
    for panel in board["panels"]:
        if panel.get("type") != "timeseries":
            continue
        result = {"title": panel["title"], "targets": []}
        for target in panel["targets"]:
            query = {"refId": target["refId"], "datasource": target["datasource"], "expr": target["expr"],
                     "intervalMs": 5000, "maxDataPoints": 500}
            body = call("/api/ds/query", {"queries": [query], "from": str(int(start * 1000)), "to": str(int(end * 1000))})
            answer = body["results"][target["refId"]]
            frames = answer.get("frames", [])
            points = sum(len(f["data"]["values"][0]) for f in frames if f.get("data", {}).get("values"))
            result["targets"].append({"refId": target["refId"], "legend": target["legendFormat"],
                                      "frames": len(frames), "points": points, "error": answer.get("error")})
        panels.append(result)
    return {"checked_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
            "window": {"from": round(start), "to": round(end)}, "health": health,
            "dashboard": {"uid": board["uid"], "title": board["title"], "version": board.get("version")},
            "panels": panels}


# ---------------------------------------------------------------------------------------------------- runs

def configure():
    env = dict(os.environ, **TARGET_ENV)
    bl.run(bl.COMPOSE + ["up", "-d", "--force-recreate", "--no-deps", "app"], env=env, capture_output=True)
    bl.wait_app()
    m = bl.scrape()
    guards = "triprush_supplier_circuit_state" in m and "triprush_supplier_bulkhead_available" in m
    cache = any(labels.get("cache") == "stayDetail" for labels, _ in m.get("cache_gets_total", []))
    parallel = any(labels.get("name", "").startswith("detail.") for labels, _ in m.get("executor_active_threads", []))
    if not guards or not cache or parallel:
        raise SystemExit(f"target combination not applied: guards={guards} cache={cache} parallel={parallel}")
    return {"profile": "cg4", "execution": "sequential", "detail_cache": "ON", "detail_overall": "1000ms",
            "price_check_overall": "850ms", "supplier_stage": "550ms"}


def run_one(scenario, rep):
    run_id = f"{scenario}-r{rep}"
    summary_path = RUNS / f"{run_id}-summary.json"
    host_before = rs.quiet_host(run_id)
    config = configure()
    mode = MODE[scenario]
    bl.log(f"{run_id}: target combination, {mode} at R={RATE}, faults {timeline(scenario)}")
    env = dict(os.environ, MODE=mode, RATE=str(RATE), WARMUP_SECONDS=str(WARMUP), DURATION_SECONDS=str(DURATION),
               IDS_FILE=str(bl.WORK / "k6-stay-ids.json"), TARGET=bl.APP, FAULT=K6_FAULT[scenario])
    rs.clear_faults()
    sampler = Sampler()
    sampler.start()
    started = time.time()
    snapshot = Snapshot(started + WARMUP)
    snapshot.start()
    scheduler = FaultScheduler(scenario, started)
    scheduler.start()
    usage_before = resource.getrusage(resource.RUSAGE_CHILDREN)
    result = subprocess.run(["k6", "run", "--quiet", "--summary-export", str(summary_path),
                             str(bl.PERF / "k6" / "phase5.js")], cwd=ROOT, env=env, capture_output=True, text=True)
    usage_after = resource.getrusage(resource.RUSAGE_CHILDREN)
    finished = time.time()
    events = scheduler.finish()
    after = counters()
    drained = drain(finished)
    samples = sampler.finish()
    snapshot.join(timeout=10)
    rs.clear_faults()
    measure_end = started + WARMUP + DURATION
    prometheus_path = RUNS / f"{run_id}-prometheus.json"
    window = prometheus_window(started + WARMUP, measure_end)
    prometheus_path.write_text(json.dumps(window) + "\n")
    prom_ok, prom_points = prometheus_up(window)
    summary = json.loads(summary_path.read_text())

    stages, reasons, observations = {}, [], []
    for name, (offset, seconds, factor) in STAGES[mode].items():
        view = stage_view(summary, name, seconds, RATE * factor)
        kind = stage_kind(scenario, name)
        stats = window_stats(samples, started + WARMUP + offset, started + WARMUP + offset + seconds)
        stages[name] = {"offset_s": offset, "seconds": seconds, "kind": kind, "k6": view,
                        "ratios": denominators(view, kind), "resources": stats, "saturated": saturated(stats)}
        if not enough_samples(stats, seconds):
            reasons.append(f"resource_samples_{name}")
        if view["checks_rate"] < 1:
            reasons.append(f"contract_checks_{name}")
        enforce = mode not in FIRST_STAGE or name == FIRST_STAGE[mode]
        if view["dropped"] > 0:
            (reasons if enforce else observations).append(f"dropped_{name}")
        if view["achieved_rate"] < view["target_rate"] * bl.RATE_TOLERANCE:
            (reasons if enforce else observations).append(f"rate_not_reached_{name}")
    vus_peak = (summary["metrics"].get("vus") or {}).get("max")
    vus_max = (summary["metrics"].get("vus_max") or {}).get("max")
    generator_limited = bool(vus_peak and vus_max and vus_peak >= vus_max
                             and any(s["k6"]["dropped"] for s in stages.values()))
    k6_cpu_s = (usage_after.ru_utime + usage_after.ru_stime) - (usage_before.ru_utime + usage_before.ru_stime)
    if result.returncode != 0:
        reasons.append(f"k6_exit_{result.returncode}")
    if generator_limited:
        reasons.append("generator_limited")
    if not drained["idle"]:
        reasons.append("resources_not_drained")
    if snapshot.value is None or abs(snapshot.taken_at - (started + WARMUP)) > 1.0:
        reasons.append("measure_snapshot")
    if len(events) != len(timeline(scenario)) or any(e["lag_ms"] > 1000 for e in events):
        reasons.append("fault_schedule")
    before_measure = [s for s in samples if "error" not in s and s["t"] <= started + WARMUP]
    at_start = before_measure[-1] if before_measure else {}
    if at_start.get("circuit_offers") != 0 or at_start.get("circuit_recheck") != 0:
        reasons.append("circuit_not_closed_at_measure_start")
    if not prom_ok:
        reasons.append("prometheus_not_scraping")
    (RUNS / f"{run_id}-samples.json").write_text(json.dumps(samples) + "\n")
    recheck_states = [{"t": s["t"], "circuit_offers": s.get("circuit_recheck")} for s in samples if "error" not in s]
    record = {
        "run": run_id, "scenario": scenario, "mode": mode, "rep": rep, "config": config, "rate": RATE,
        "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "host": {"before": host_before, "after": rs.host_state()},
        "started_at": dt.datetime.fromtimestamp(started, dt.timezone.utc).isoformat(timespec="seconds"),
        "started_epoch": round(started, 3), "k6_finished_epoch": round(finished, 3),
        "k6_exit": result.returncode, "k6_stderr_tail": result.stderr[-2000:],
        "generator": {"vus_peak": vus_peak, "vus_max": vus_max, "limited": generator_limited,
                      "k6_cpu_seconds": round(k6_cpu_s, 1),
                      "k6_cpu_cores_mean": round(k6_cpu_s / (finished - started), 3)},
        "valid": not reasons, "reasons": reasons, "observations": observations, "stages": stages,
        "measure_resources": window_stats(samples, started + WARMUP, measure_end),
        "fault_events": [dict(e, offset_actual_s=round(e["at"] - started, 2)) for e in events],
        "circuit_timeline": {"offers": rs.circuit_timeline(samples, started),
                             "recheck": rs.circuit_timeline(recheck_states, started)},
        "snapshot_offset_s": round(snapshot.taken_at - started, 2) if snapshot.taken_at else None,
        "drain": drained, "counters_delta": rs.delta(snapshot.value, after) if snapshot.value else None,
        "prometheus": {"file": f"runs/{run_id}-prometheus.json", "up_all_1": prom_ok, "up_points": prom_points,
                       "sha256": bl.sha256(prometheus_path)},
        "summary_file": f"runs/{run_id}-summary.json", "summary_sha256": bl.sha256(summary_path),
        "samples_file": f"runs/{run_id}-samples.json",
    }
    (RUNS / f"{run_id}.json").write_text(json.dumps(record, indent=2) + "\n")
    brief = " ".join(f"{n}:p95={s['k6']['p95_ms']:.0f}ms,drop={s['k6']['dropped']}" for n, s in stages.items()
                     if s["k6"]["p95_ms"] is not None)
    bl.log(f"{run_id}: {brief} k6cpu={record['generator']['k6_cpu_cores_mean']} drain={drained['seconds_after_k6']}s "
           f"-> {'valid' if not reasons else reasons} {observations or ''}")
    return record


def plan(reps, only):
    """The scenario order rotates by two per repetition (9.1 실험군 순서 교차)."""
    runs = []
    for rep in range(1, reps + 1):
        shift = (rep - 1) * 2 % len(SCENARIOS)
        order = SCENARIOS[shift:] + SCENARIOS[:shift]
        runs += [(s, rep) for s in order]
    return [r for r in runs if not only or r[0] in only]


# ---------------------------------------------------------------------------------------------------- summary

def spike_tail(record):
    """9.2 Spike: queues back in the initial range during the last 60s (fixed rule SPIKE_TAIL). An invalid run is not
    judged: its samples may be missing."""
    if not record["valid"]:
        return {"recovered": None, "not_judged": record["reasons"]}
    base, tail = record["stages"]["base"], record["stages"]["tail"]
    b, t = base["resources"], tail["resources"]
    p95_limit = max(base["k6"]["p95_ms"] * SPIKE_TAIL["p95_factor"], base["k6"]["p95_ms"] + SPIKE_TAIL["p95_slack_ms"])
    checks = {
        "tail_p95_within": tail["k6"]["p95_ms"] <= p95_limit,
        "tail_busy_median_within": t["tomcat_busy_median"] <= b["tomcat_busy_peak"] + SPIKE_TAIL["busy_slack"],
        "tail_db_pending_within": t["hikari_pending_share"] <= b["hikari_pending_share"] + SPIKE_TAIL["pending_share_slack"],
        "tail_supplier_pending_within": t["supplier_pool_pending_share"]
        <= b["supplier_pool_pending_share"] + SPIKE_TAIL["pending_share_slack"],
        "tail_no_drops": tail["k6"]["dropped"] == 0,
    }
    return {"p95_limit_ms": round(p95_limit, 1), "checks": checks, "recovered": all(checks.values())}


def stress_first_saturation(record):
    """9.2 Stress: the first unstable stage; None means stable throughout, unless the invalid run is not judged."""
    if not record["valid"]:
        return {"first_unstable_stage": None, "signals": [], "not_judged": record["reasons"]}
    for name in ("s1", "s2", "s3"):
        stage = record["stages"][name]
        signals = list(stage["saturated"])
        if stage["k6"]["dropped"]:
            signals.append("k6_dropped")
        if stage["k6"]["achieved_rate"] < stage["k6"]["target_rate"] * bl.RATE_TOLERANCE:
            signals.append("rate_not_reached")
        if signals:
            return {"first_unstable_stage": name, "signals": signals}
    return {"first_unstable_stage": None, "signals": []}


def recovery(record):
    """9.2 Recovery: per operation, seconds from the fault clear to CLOSED and from the re-fault to OPEN (2s samples)."""
    events = {e["action"]: e for e in record["fault_events"]}
    clear = events.get("clear", {}).get("offset_actual_s")
    refault = [e["offset_actual_s"] for e in record["fault_events"] if e["action"] == "fail503"][1:]
    out = {}
    for operation, states in record["circuit_timeline"].items():
        closed = next((s["offset_s"] for s in states if clear is not None and s["offset_s"] >= clear
                       and s["state"] == "CLOSED"), None)
        reopened = next((s["offset_s"] for s in states if refault and s["offset_s"] >= refault[0]
                         and s["state"] == "OPEN"), None)
        out[operation] = {"closed_after_clear_s": None if closed is None else round(closed - clear, 1),
                          "open_after_refault_s": None if reopened is None else round(reopened - refault[0], 1)}
    return out


HYPOTHESES = {
    # 9.5, judged per valid run (p95 never averaged): (scenario, stage, field, ratio key, comparison, limit)
    "normal_detail_p95_le_500ms": ("normal", "measure", "p95_ms", None, "le", 500.0),
    "normal_http_success_ge_99_9pct": ("normal", "measure", None, "http_success_rate", "ge", 0.999),
    "normal_valid_price_ge_99pct": ("normal", "measure", None, "valid_price_rate", "ge", 0.99),
    "normal_dropped_zero": ("normal", "measure", "dropped", None, "le", 0),
    "latency_detail_p95_le_1000ms": ("latency", "measure", "p95_ms", None, "le", 1000.0),
}
PHASE3_HOTKEY = ROOT / "docs" / "experiments" / "phase3" / "hotkey-results.json"


def hypotheses(records):
    out = {}
    for name, (scenario, stage, field, ratio, op, limit) in HYPOTHESES.items():
        values = []
        for r in sorted((r for r in records if r["scenario"] == scenario and r["valid"]), key=lambda r: r["rep"]):
            st = r["stages"][stage]
            values.append(st["k6"][field] if field else st["ratios"][ratio])
        holds = bool(values) and all((v <= limit) if op == "le" else (v >= limit) for v in values)
        out[name] = {"scenario": scenario, "stage": stage, "metric": field or ratio, "op": op, "limit": limit,
                     "values_valid_runs": values, "verdict": None if not values else ("SUPPORTED" if holds else "REJECTED")}
    hot = json.loads(PHASE3_HOTKEY.read_text())["cells"]["on"]["hit_rate"]
    out["hotkey_hit_rate_ge_90pct"] = {"source": "docs/experiments/phase3/hotkey-results.json cells.on.hit_rate",
                                       "op": "ge", "limit": 0.9, "values_valid_runs": hot,
                                       "verdict": "SUPPORTED" if all(v >= 0.9 for v in hot) else "REJECTED"}
    return out


def summarize():
    records = [json.loads(p.read_text()) for p in sorted(RUNS.glob("*-r[0-9].json"))]
    cells = {}
    for scenario in SCENARIOS:
        items = sorted((r for r in records if r["scenario"] == scenario), key=lambda r: r["rep"])
        if not items:
            continue
        valid = [r for r in items if r["valid"]]
        cell = {"runs": [r["run"] for r in items], "valid_runs": len(valid), "reasons": [r["reasons"] for r in items],
                "observations": [r["observations"] for r in items], "stages": {}}
        for stage in items[0]["stages"]:
            pick = lambda f: [f(r["stages"][stage]) for r in items]
            p95_valid = [r["stages"][stage]["k6"]["p95_ms"] for r in valid if r["stages"][stage]["k6"]["p95_ms"] is not None]
            cell["stages"][stage] = {
                "p50_ms": pick(lambda s: s["k6"]["p50_ms"]), "p95_ms": pick(lambda s: s["k6"]["p95_ms"]),
                "p99_ms": pick(lambda s: s["k6"]["p99_ms"]),
                "p95_ms_median_valid": statistics.median(p95_valid) if p95_valid else None,
                "started": pick(lambda s: s["k6"]["started"]), "dropped": pick(lambda s: s["k6"]["dropped"]),
                "achieved_rate": pick(lambda s: s["k6"]["achieved_rate"]),
                "ratios": pick(lambda s: s["ratios"]), "saturated": pick(lambda s: s["saturated"]),
                "process_cpu_mean": pick(lambda s: s["resources"].get("process_cpu_mean")),
                "tomcat_busy_peak": pick(lambda s: s["resources"].get("tomcat_busy_peak")),
                "hikari_pending_share": pick(lambda s: s["resources"].get("hikari_pending_share")),
                "bulkhead_min_available": pick(lambda s: s["resources"].get("bulkhead_min_available")),
            }
        cd = lambda r, key: {k: round(v) for k, v in ((r["counters_delta"] or {}).get(key) or {}).items()}
        for key in ("attempts", "rejections", "transitions", "price_check_results", "detail_responses", "cache_gets"):
            cell[key] = [cd(r, key) for r in items]
        cell["mysql_com_select"] = [(r["counters_delta"] or {}).get("mysql_com_select") for r in items]
        cell["drain_seconds"] = [r["drain"]["seconds_after_k6"] for r in items]
        cell["k6_cpu_cores_mean"] = [r["generator"]["k6_cpu_cores_mean"] for r in items]
        cell["circuit_timeline"] = [r["circuit_timeline"] for r in items]
        if scenario == "spike":
            cell["spike_tail"] = [spike_tail(r) for r in items]
        if scenario in ("recheck", "mix"):
            cell["recovery"] = [recovery(r) for r in items]
        if scenario == "stress":
            cell["stress_first_saturation"] = [stress_first_saturation(r) for r in items]
        cells[scenario] = cell
    manifest_hypotheses = hypotheses(records)
    manifest = {
        "experiment": "phase5-performance", "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "configuration": "target combination (cg4 sequential, cache ON, deadlines 1000/850/550ms)",
        "note": "Per-run values in rep order; p95 is never averaged. Ratios use started requests (k6 iterations) "
                "as the denominator (9.4). Counter deltas run from the measure-start snapshot to k6 exit.",
        "rules": {"saturation": SATURATION, "spike_tail": SPIKE_TAIL, "rate_tolerance": bl.RATE_TOLERANCE},
        "environment": "environment.json", "seed_manifest": "seed-manifest.json",
        "dashboard_check": "dashboard-check.json",
        "runs": len(records), "valid_runs": sum(1 for r in records if r["valid"]), "cells": cells,
        "hypotheses": manifest_hypotheses,
    }
    (EVIDENCE / "results.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def environment():
    env = bl.environment()
    out = lambda argv: subprocess.run(argv, cwd=ROOT, capture_output=True, text=True).stdout.strip()
    for service in ("prometheus", "grafana"):
        container = out(bl.COMPOSE + ["ps", "-q", service])
        env["containers"][service] = {
            "image": out(["docker", "inspect", "--format", "{{.Config.Image}}", container]),
            "cpus": float(out(["docker", "inspect", "--format", "{{.HostConfig.NanoCpus}}", container]) or 0) / 1e9,
            "memory_bytes": int(out(["docker", "inspect", "--format", "{{.HostConfig.Memory}}", container]) or 0),
        }
    env["app_config"] = {
        "configuration": "target combination (PROJECT_PLAN 9.3 목표 조합) on the chosen structure",
        "resilience": "cg4: target HTTP 25/50/425ms, per-operation circuit breaker, shared bulkhead 12 (wait 0)",
        "execution": "sequential (Phase 4 decision, ADR-0006)", "detail_cache": "ON (5m, 10,000)", "retry": "OFF",
        "deadline": {"detail_overall_ms": 1000, "price_check_overall_ms": 850, "supplier_stage_ms": 550,
                     "stay_ms": 200, "review_ms": 150, "reserve_ms": 100},
        "env": TARGET_ENV,
    }
    env["workload"]["k6_script"] = "perf/k6/phase5.js"
    env["workload"]["stages"] = STAGES
    env["workload"]["recheck_body"] = {"roomId": "room-1", "rateId": "rate-1",
                                       "displayedPrice": "240000 KRW TOTAL_INCL_TAX_FEES"}
    env["faults"] = {"latency": fault_mapping("latency"), "fail503": fault_mapping("fail503"),
                     "timelines": {s: timeline(s) for s in SCENARIOS}}
    env["observability"] = {"prometheus_scrape_interval_s": 5, "grafana_dashboard_uid": "triprush-phase5"}
    return env


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--only", default="")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--keep-stack", action="store_true")
    parser.add_argument("--smoke", metavar="DIR", help="diagnostic run to DIR (10s warm-up, one rep, battery allowed)")
    args = parser.parse_args()
    only = {s for s in args.only.split(",") if s}
    global EVIDENCE, RUNS, WARMUP
    if args.smoke:
        EVIDENCE = Path(args.smoke)
        RUNS = EVIDENCE / "runs"
        WARMUP = 10
        # Smoke keeps the stage layout (stress/spike need 180s); only the warm-up is shortened. Never evidence.
        rs.quiet_host = lambda run_id: dict(rs.host_state(), waited_s=0, smoke=True)
    RUNS.mkdir(parents=True, exist_ok=True)
    bl.prepare()
    rs.clear_faults()
    if not args.resume or not (EVIDENCE / "environment.json").exists():
        (EVIDENCE / "environment.json").write_text(json.dumps(environment(), indent=2) + "\n")
        (EVIDENCE / "seed-manifest.json").write_text((bl.WORK / "seed-manifest.json").read_text())
    todo = plan(1 if args.smoke else args.reps, only)
    bl.log(f"{len(todo)} runs planned")
    last = None
    for index, (scenario, rep) in enumerate(todo, 1):
        run_id = f"{scenario}-r{rep}"
        if args.resume and (RUNS / f"{run_id}.json").exists():
            bl.log(f"[{index}/{len(todo)}] {run_id}: already recorded, skipped")
            continue
        bl.log(f"[{index}/{len(todo)}] {run_id}")
        last = run_one(scenario, rep)
    if last is not None:
        # Whole campaign window: every detail and re-check panel has data from some run (Prometheus keeps 2 days).
        recorded = [json.loads(p.read_text()) for p in RUNS.glob("*-r[0-9].json")]
        start = min(r["started_epoch"] for r in recorded)
        end = max(r["k6_finished_epoch"] for r in recorded)
        check = grafana_check(start, end)
        (EVIDENCE / "dashboard-check.json").write_text(json.dumps(check, indent=2, ensure_ascii=False) + "\n")
        empty = [p["title"] for p in check["panels"] if not any(t["points"] for t in p["targets"])]
        bl.log(f"grafana: {len(check['panels'])} panels queried, without data: {empty}")
    manifest = summarize()
    bl.log(f"done: {manifest['valid_runs']}/{manifest['runs']} valid runs -> {EVIDENCE / 'results.json'}")
    if not args.keep_stack:
        bl.run(bl.COMPOSE + ["down", "-v"], capture_output=True)


if __name__ == "__main__":
    main()
