#!/usr/bin/env python3
"""Phase 4 Parallel Query Test runner (PROJECT_PLAN 8, 9.2 Parallel Query Test, 9.3 comparison groups 4 <-> 5).

Same environment, seed, arrival model (R=110 req/s), ID order and 60s warm-up + 180s measure as Phases 1-3.
Resilience is fixed to group 4 (target HTTP 25/50/425ms, circuit breaker, shared bulkhead 12), cache OFF, retry OFF,
common experiment deadline (5s overall, supplier stage 4s, review 150ms). Only the execution of the two optional
detail areas changes:
  g4  sequential: reviews, then the supplier, on the Tomcat request thread           (profile cg4)
  g5  parallel:   reviews and supplier submitted together to bounded executors      (profiles cg4,cg5)
      review executor 16 threads / queue 32, supplier executor 12 threads / queue 12

Scenarios:
  normal        normal supplier (50/100/200ms tiers), review query as is (about 1ms)          x reps
  review-delay  normal supplier, every review lookup delayed 100ms before its DB call          x reps
                (experiment-only TRIPRUSH_EXPERIMENT_REVIEW_DELAY; holds no DB connection)
  latency       supplier answers after 2s from the measure start (Phase 2 latency fault)      x 1
                isolation check: the review executor and the reviews must stay unaffected

Counters are snapshotted at the measure start and after k6 exits; gauges (executor active/queued, pools, Tomcat)
are sampled every 2s; after k6 exits the runner measures how long supplier pool leases, bulkhead permits, executor
threads, DB connections and Tomcat threads take to return. The app is recreated per run; group order alternates
per repetition.

Usage: python3 perf/concurrency.py [--reps 3] [--only normal,review-delay] [--resume]
"""
import argparse
import json
import os
import statistics
import subprocess
import threading
import time
from pathlib import Path

import baseline as bl
import resilience as rs

ROOT = bl.ROOT
EVIDENCE = ROOT / "docs" / "experiments" / "phase4"
RUNS = EVIDENCE / "runs"
RATE = 110
WARMUP = 60
DURATION = 180
GROUPS = {4: "cg4", 5: "cg4,cg5"}
GROUP_NAMES = {4: "4. timeout + circuit breaker + bulkhead, sequential",
               5: "5. group 4 + parallel reviews/offers (bounded executors)"}
SCENARIOS = ("normal", "review-delay", "latency")
REVIEW_DELAY = {"normal": "0ms", "review-delay": "100ms", "latency": "0ms"}
FAULT = {"normal": "none", "review-delay": "none", "latency": "latency"}
DRAIN_LIMIT_S = 30


def queue_wait(m):
    out = {}
    for area in ("review", "supplier"):
        out[area] = {"count": rs.optional(m, "triprush_detail_lookup_queue_wait_seconds_count", area=area),
                     "sum_s": rs.optional(m, "triprush_detail_lookup_queue_wait_seconds_sum", area=area)}
    return out


def counters():
    m = bl.scrape()
    return {
        "attempts": rs.series(m, "triprush_supplier_http_attempts_total", ("operation", "result")),
        "rejections": rs.series(m, "triprush_supplier_resilience_rejections_total", ("operation", "reason")),
        "transitions": rs.series(m, "triprush_supplier_circuit_transitions_total", ("operation", "from", "to")),
        "lookups": rs.series(m, "triprush_detail_lookups_total", ("area", "result")),
        "queue_wait": queue_wait(m),
        "server_detail_requests": bl.value(m, "http_server_requests_seconds_count", uri="/stays/{stayId}/detail"),
    }


def delta(before, after):
    out = rs.delta({k: v for k, v in before.items() if k != "queue_wait"},
                   {k: v for k, v in after.items() if k != "queue_wait"})
    waits = {}
    for area in ("review", "supplier"):
        b, a = before["queue_wait"][area], after["queue_wait"][area]
        if a["count"] is None:
            waits[area] = None
            continue
        count = a["count"] - (b["count"] or 0)
        total = a["sum_s"] - (b["sum_s"] or 0)
        waits[area] = {"tasks": round(count), "mean_ms": round(total / count * 1000, 3) if count else None}
    out["queue_wait"] = waits
    return out


def executor_gauge(m, metric, area):
    """Micrometer ExecutorServiceMetrics gauge for one detail executor; None when the executor does not exist (g4)."""
    values = [v for labels, v in m.get(metric, []) if labels.get("name") == f"detail.{area}"]
    return sum(values) if values else None


def gauges(m):
    g = rs.gauges(m)
    for area in ("review", "supplier"):
        g[f"executor_{area}_active"] = executor_gauge(m, "executor_active_threads", area)
        g[f"executor_{area}_queued"] = executor_gauge(m, "executor_queued_tasks", area)
    return g


class Sampler(rs.Sampler):
    def run(self):
        while not self.stop_event.is_set():
            try:
                self.samples.append(dict(t=round(time.time(), 1), **gauges(bl.scrape())))
            except OSError as error:
                self.samples.append({"t": round(time.time(), 1), "error": type(error).__name__})
            self.stop_event.wait(2)


def drain(k6_finished):
    """Seconds after k6 exit until leases, permits, executor and DB/Tomcat threads are back to idle."""
    deadline = time.time() + DRAIN_LIMIT_S
    last = None
    while time.time() < deadline:
        try:
            g = gauges(bl.scrape())
        except OSError:
            time.sleep(0.2)
            continue
        last = g
        executors_idle = all(not g[f"executor_{a}_{k}"] for a in ("review", "supplier") for k in ("active", "queued"))
        # The scrape itself occupies one Tomcat thread.
        idle = (g["supplier_pool_leased"] == 0
                and (g["bulkhead_available"] is None or g["bulkhead_available"] == g["bulkhead_max"])
                and executors_idle and g["hikari_active"] == 0 and g["tomcat_busy"] <= 1)
        if idle:
            return {"idle": True, "seconds_after_k6": round(time.time() - k6_finished, 2), "state": g}
        time.sleep(0.2)
    return {"idle": False, "seconds_after_k6": None, "state": last}


def configure(group, scenario):
    env = dict(os.environ, TRIPRUSH_PERF_PROFILE=GROUPS[group], TRIPRUSH_PERF_DETAIL_OVERALL="5s",
               TRIPRUSH_PERF_PRICE_CHECK_OVERALL="5s", TRIPRUSH_PERF_CACHE_ENABLED="false",
               TRIPRUSH_PERF_REVIEW_DELAY=REVIEW_DELAY[scenario])
    bl.run(bl.COMPOSE + ["up", "-d", "--force-recreate", "--no-deps", "app"], env=env, capture_output=True)
    bl.wait_app()
    m = bl.scrape()
    parallel = any(labels.get("name") == "detail.supplier" for labels, _ in m.get("executor_active_threads", []))
    guards = "triprush_supplier_circuit_state" in m and "triprush_supplier_bulkhead_available" in m
    cache = any(labels.get("cache") == "stayDetail" for labels, _ in m.get("cache_gets_total", []))
    if parallel != (group == 5) or not guards or cache:
        raise SystemExit(f"group {group} not applied: parallel={parallel} guards={guards} cache={cache}")
    return {"profile": GROUPS[group], "execution": "parallel" if parallel else "sequential",
            "review_delay": REVIEW_DELAY[scenario], "detail_overall": "5s", "detail_cache": "OFF"}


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


def faults(scenario):
    return [(WARMUP, "latency")] if scenario == "latency" else []


class FaultScheduler(rs.FaultScheduler):
    def __init__(self, scenario, started):
        threading.Thread.__init__(self, daemon=True)
        self.plan = faults(scenario)
        self.started = started
        self.events = []
        self.stop_event = threading.Event()


def executor_peaks(samples, started):
    measure = [s for s in samples if "error" not in s and s["t"] >= started + WARMUP]
    out = {}
    for area in ("review", "supplier"):
        for kind in ("active", "queued"):
            values = [s[f"executor_{area}_{kind}"] for s in measure if s.get(f"executor_{area}_{kind}") is not None]
            out[f"executor_{area}_{kind}_peak"] = max(values) if values else None
    return out


def run_one(scenario, group, rep):
    run_id = f"{scenario}-g{group}-r{rep}"
    summary_path = RUNS / f"{run_id}-summary.json"
    host_before = rs.quiet_host(run_id)
    config = configure(group, scenario)
    bl.log(f"{run_id}: group {group} ({config['execution']}), review delay {config['review_delay']}, {RATE} req/s, "
           f"faults {faults(scenario)}")
    env = dict(os.environ, RATE=str(RATE), WARMUP_SECONDS=str(WARMUP), DURATION_SECONDS=str(DURATION),
               IDS_FILE=str(bl.WORK / "k6-stay-ids.json"), TARGET=bl.APP, FAULT=FAULT[scenario])
    rs.clear_faults()
    sampler = Sampler()
    sampler.start()
    started = time.time()
    snapshot = Snapshot(started + WARMUP)
    snapshot.start()
    scheduler = FaultScheduler(scenario, started)
    scheduler.start()
    result = subprocess.run(["k6", "run", "--quiet", "--summary-export", str(summary_path),
                             str(bl.PERF / "k6" / "detail-resilience.js")], cwd=ROOT, env=env,
                            capture_output=True, text=True)
    finished = time.time()
    events = scheduler.finish()
    after = counters()
    drained = drain(finished)
    samples = sampler.finish()
    snapshot.join(timeout=10)
    rs.clear_faults()
    summary = json.loads(summary_path.read_text())
    view = rs.measure_view(summary)
    view["failed_rate"] = view["failed_rate"] or 0
    counters_delta = delta(snapshot.value, after) if snapshot.value else None
    reasons = []
    if result.returncode != 0:
        reasons.append(f"k6_exit_{result.returncode}")
    if view["dropped"] > 0:
        reasons.append("k6_dropped")
    if view["achieved_rate"] < RATE * bl.RATE_TOLERANCE:
        reasons.append("rate_not_reached")
    if view["checks_rate"] < 1:
        reasons.append("contract_checks")
    if not drained["idle"]:
        reasons.append("resources_not_drained")
    if snapshot.value is None or abs(snapshot.taken_at - (started + WARMUP)) > 1.0:
        reasons.append("measure_snapshot")
    if len(events) != len(faults(scenario)) or any(e["lag_ms"] > 1000 for e in events):
        reasons.append("fault_schedule")
    before_measure = [s for s in samples if "error" not in s and s["t"] <= started + WARMUP]
    state_at_start = before_measure[-1].get("circuit_offers") if before_measure else None
    if state_at_start != 0:
        reasons.append("circuit_not_closed_at_measure_start")
    (RUNS / f"{run_id}-samples.json").write_text(json.dumps(samples) + "\n")
    record = {
        "run": run_id, "scenario": scenario, "group": group, "group_name": GROUP_NAMES[group], "rep": rep,
        "config": config, "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "host": {"before": host_before, "after": rs.host_state()},
        "started_at": rs.dt.datetime.fromtimestamp(started, rs.dt.timezone.utc).isoformat(timespec="seconds"),
        "k6_exit": result.returncode, "k6_stderr_tail": result.stderr[-2000:],
        "valid": not reasons, "reasons": reasons, "k6": view,
        "saturation": dict(rs.saturation(samples, started), **executor_peaks(samples, started)),
        "fault_events": [dict(e, offset_actual_s=round(e["at"] - started, 2)) for e in events],
        "circuit_offers_timeline": rs.circuit_timeline(samples, started),
        "circuit_offers_at_measure_start": state_at_start,
        "snapshot_offset_s": round(snapshot.taken_at - started, 2) if snapshot.taken_at else None,
        "drain": drained, "counters_delta": counters_delta,
        "summary_file": f"runs/{run_id}-summary.json", "summary_sha256": bl.sha256(summary_path),
        "samples_file": f"runs/{run_id}-samples.json",
    }
    (RUNS / f"{run_id}.json").write_text(json.dumps(record, indent=2) + "\n")
    lk = (counters_delta or {}).get("lookups", {})
    bl.log(f"{run_id}: p50={view['p50_ms']:.1f} p95={view['p95_ms']:.1f} p99={view['p99_ms']:.1f}ms "
           f"rate={view['achieved_rate']} dropped={view['dropped']} unknown={view['offers_unknown']} "
           f"reviews_unavailable={view['reviews_unavailable']} lookups={ {k: round(v) for k, v in lk.items()} } "
           f"drain={drained['seconds_after_k6']}s -> {'valid' if not reasons else reasons}")
    return record


def plan(reps, only):
    """Group order alternates per repetition (9.1 실험군 순서 교차); latency is a single isolation pair."""
    runs = []
    for rep in range(1, reps + 1):
        order = [4, 5] if rep % 2 == 1 else [5, 4]
        for scenario in ("normal", "review-delay"):
            runs += [(scenario, g, rep) for g in order]
    runs += [("latency", g, 1) for g in (4, 5)]
    return [r for r in runs if not only or r[0] in only]


def summarize():
    records = [json.loads(p.read_text()) for p in sorted(RUNS.glob("*-r[0-9].json"))]
    cells = {}
    for scenario in SCENARIOS:
        for group in GROUPS:
            items = sorted((r for r in records if r["scenario"] == scenario and r["group"] == group),
                           key=lambda r: r["rep"])
            if not items:
                continue
            pick = lambda f: [f(r) for r in items]
            valid = [r for r in items if r["valid"]]
            med = lambda key: statistics.median(r["k6"][key] for r in valid) if valid else None
            deltas = lambda r, key: {k: round(v) for k, v in (r["counters_delta"] or {}).get(key, {}).items()}
            cells[f"{scenario}|g{group}"] = {
                "runs": pick(lambda r: r["run"]), "valid_runs": len(valid),
                "p50_ms": pick(lambda r: r["k6"]["p50_ms"]), "p95_ms": pick(lambda r: r["k6"]["p95_ms"]),
                "p99_ms": pick(lambda r: r["k6"]["p99_ms"]),
                "p50_ms_median_valid": med("p50_ms"), "p95_ms_median_valid": med("p95_ms"),
                "p99_ms_median_valid": med("p99_ms"),
                "requests": pick(lambda r: r["k6"]["requests"]),
                "partial_rate": pick(lambda r: r["k6"]["partial_rate"]),
                **{name: pick(lambda r, n=name: r["k6"][n]) for name in rs.OUTCOMES},
                "lookups": pick(lambda r: deltas(r, "lookups")),
                "queue_wait": pick(lambda r: (r["counters_delta"] or {}).get("queue_wait")),
                "supplier_attempts": pick(lambda r: deltas(r, "attempts")),
                "rejections": pick(lambda r: deltas(r, "rejections")),
                "process_cpu_mean": pick(lambda r: r["saturation"].get("process_cpu_mean")),
                "jvm_live_threads_peak": pick(lambda r: r["saturation"].get("jvm_live_threads_peak")),
                "tomcat_busy_peak": pick(lambda r: r["saturation"].get("tomcat_busy_peak")),
                "executor_peaks": pick(lambda r: {k: v for k, v in r["saturation"].items() if k.startswith("executor_")}),
                "drain_seconds": pick(lambda r: r["drain"]["seconds_after_k6"]),
                "reasons": pick(lambda r: r["reasons"]),
            }
    manifest = {
        "experiment": "phase4-concurrency", "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "groups": GROUP_NAMES, "resilience_profile": "cg4", "detail_cache": "OFF", "review_delay": REVIEW_DELAY,
        "note": "Per-run values in rep order; p95 is never averaged. Counter deltas run from the measure-start "
                "snapshot to k6 exit.",
        "environment": "environment.json", "seed_manifest": "seed-manifest.json",
        "runs": len(records), "valid_runs": sum(1 for r in records if r["valid"]), "cells": cells,
    }
    (EVIDENCE / "results.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def environment():
    env = bl.environment()
    env["app_config"] = {
        "comparison": "9.3 group 4 (sequential) <-> group 5 (parallel reviews/offers); everything else fixed",
        "resilience": "cg4: target HTTP 25/50/425ms, circuit breaker per operation, shared bulkhead 12 (wait 0)",
        "execution": {"g4": "sequential on the request thread",
                      "g5": {"review_executor": {"threads": 16, "queue": 32},
                             "supplier_executor": {"threads": 12, "queue": 12},
                             "rejection": "AbortPolicy -> area fallback", "await": "Future.get(stage remaining)",
                             "context": "MDC copied explicitly, cleared after each task"}},
        "per_request_http_limit": "lease/response = min(configured, remaining supplier stage)",
        "detail_cache": "OFF", "retry": "OFF",
        "deadline": {"overall_s": 5, "supplier_stage_s": 4, "stay_ms": 200, "review_ms": 150, "reserve_ms": 100},
        "review_delay": REVIEW_DELAY,
    }
    env["workload"]["k6_script"] = "perf/k6/detail-resilience.js"
    env["faults"] = {"latency": rs.fault_mapping("latency")}
    return env


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--only", default="")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--keep-stack", action="store_true")
    parser.add_argument("--smoke", metavar="DIR", help="diagnostic run to DIR with 10s + 20s, one rep")
    args = parser.parse_args()
    only = {s for s in args.only.split(",") if s}
    global EVIDENCE, RUNS, WARMUP, DURATION
    if args.smoke:
        EVIDENCE = Path(args.smoke)
        RUNS = EVIDENCE / "runs"
        WARMUP, DURATION = 10, 20
        rs.WARMUP, rs.DURATION = WARMUP, DURATION
        # Diagnostic only: record the host state without refusing battery power (smoke runs are never evidence).
        rs.quiet_host = lambda run_id: dict(rs.host_state(), waited_s=0, smoke=True)
    RUNS.mkdir(parents=True, exist_ok=True)
    bl.prepare()
    rs.clear_faults()
    if not args.resume or not (EVIDENCE / "environment.json").exists():
        (EVIDENCE / "environment.json").write_text(json.dumps(environment(), indent=2) + "\n")
        (EVIDENCE / "seed-manifest.json").write_text((bl.WORK / "seed-manifest.json").read_text())
    todo = plan(1 if args.smoke else args.reps, only)
    bl.log(f"{len(todo)} runs planned")
    for index, (scenario, group, rep) in enumerate(todo, 1):
        run_id = f"{scenario}-g{group}-r{rep}"
        if args.resume and (RUNS / f"{run_id}.json").exists():
            bl.log(f"[{index}/{len(todo)}] {run_id}: already recorded, skipped")
            continue
        bl.log(f"[{index}/{len(todo)}] {run_id}")
        run_one(scenario, group, rep)
    manifest = summarize()
    bl.log(f"done: {manifest['valid_runs']}/{manifest['runs']} valid runs -> {EVIDENCE / 'results.json'}")
    if not args.keep_stack:
        bl.run(bl.COMPOSE + ["down", "-v"], capture_output=True)


if __name__ == "__main__":
    main()
