#!/usr/bin/env python3
"""Phase 2 resilience comparison runner (PROJECT_PLAN 9.2-9.3, PERFORMANCE_PLAN, RESILIENCE_POLICY).

Same environment, seed, arrival model (R=110 req/s), ID order and 60s warm-up + 180s measure as Phase 1
(perf/baseline.py). Only the comparison group (or the overall deadline) and the injected supplier fault change.

Groups (9.3): 1 safe HTTP profile, guards OFF (Phase 1 baseline) | 2 target HTTP profile (cg2) |
3 + per-operation circuit breaker (cg3) | 4 + shared semaphore bulkhead (cg4). Sequential, cache OFF, retry OFF.

Scenarios (9.2), faults injected through the WireMock admin API at measure start and recorded with timestamps:
  latency   every offers call answers validly after a fixed 2s delay          groups 1-4 x reps
  fail503   every offers call returns 503                                       groups 1-4 x reps
  fail429   every offers call returns 429                                       groups 1-4 x 1 (classification)
  contract  every offers call returns 200 with a contract-violating body        groups 1-4 x 1 (classification)
  recovery  503 for 60s -> normal for 60s -> 503 for 60s                         groups 3-4 x reps
  deadline  latency fault, group 1, overall detail deadline 1000ms (vs 5s from the latency runs) x reps

Every run restarts the app (fresh circuit and bulkhead), samples gauges every 2s, records counter deltas, and after
k6 ends measures how long the supplier pool, bulkhead permits and Tomcat threads take to drain. Results are written
per run, so an interrupted campaign continues with --resume.

Usage: python3 perf/resilience.py [--reps 3] [--only latency,fail503] [--resume]
"""
import argparse
import datetime as dt
import json
import os
import statistics
import subprocess
import threading
import time
import urllib.request
from pathlib import Path

import baseline as bl

ROOT = bl.ROOT
EVIDENCE = ROOT / "docs" / "experiments" / "phase2"
RUNS = EVIDENCE / "runs"
WIREMOCK = "http://localhost:18089/__admin"
RATE = 110
WARMUP = 60
DURATION = 180
GROUPS = {1: "", 2: "cg2", 3: "cg3", 4: "cg4"}
GROUP_NAMES = {1: "1. sequential safe baseline", 2: "2. target timeout", 3: "3. timeout + circuit breaker",
               4: "4. timeout + circuit breaker + bulkhead"}
OFFERS_ANY = "/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/offers"
RATE_TOLERANCE = bl.RATE_TOLERANCE
DRAIN_LIMIT_S = 30


def log(message):
    bl.log(message)


# ---------------------------------------------------------------------------------------------------- faults

def fault_mapping(kind):
    """A priority-1 stub that overrides the three latency-tier mappings for every stay."""
    base = json.loads((bl.PERF / "wiremock" / "mappings" / "offers-l050.json").read_text())
    request = dict(base["request"], urlPathPattern=OFFERS_ANY)
    if kind == "latency":
        response = dict(base["response"], fixedDelayMilliseconds=2000)
    elif kind == "fail503":
        response = {"status": 503}
    elif kind == "fail429":
        response = {"status": 429}
    elif kind == "contract":
        # Valid JSON, but required fields are missing: SupplierContract rejects it (CONTRACT_VIOLATION).
        response = {"status": 200, "headers": {"Content-Type": "application/json"}, "body": "{\"status\":\"AVAILABLE\"}"}
    else:
        raise ValueError(kind)
    return {"priority": 1, "request": request, "response": response, "metadata": {"triprush-fault": kind}}


def wiremock(method, path, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    req = urllib.request.Request(WIREMOCK + path, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=5) as response:
        body = response.read().decode()
        return json.loads(body) if body else {}


def clear_faults():
    wiremock("POST", "/mappings/reset")
    count = len(wiremock("GET", "/mappings")["mappings"])
    # The file mappings: three offers latency tiers, and since Phase 5 three price-check tiers.
    expected = len(list((bl.PERF / "wiremock" / "mappings").glob("*.json")))
    if count != expected:
        raise SystemExit(f"wiremock reset left {count} mappings, expected the {expected} file mappings")


def apply_fault(kind):
    return wiremock("POST", "/mappings", fault_mapping(kind))["id"]


def timeline(scenario):
    """Fault actions as (seconds after k6 start, action). Measure starts at WARMUP."""
    if scenario in ("latency", "deadline"):
        return [(WARMUP, "latency")]
    if scenario in ("fail503", "fail429", "contract"):
        return [(WARMUP, scenario)]
    if scenario == "recovery":
        return [(WARMUP, "fail503"), (WARMUP + 60, "clear"), (WARMUP + 120, "fail503")]
    raise ValueError(scenario)


def fault_event(started, offset, action, call):
    """Runs one fault change and records when it had completed: the fault is in effect from then, not from the request."""
    requested = time.time()
    call()
    at = time.time()
    return {"offset_s": offset, "action": action, "at": round(at, 3), "call_ms": round((at - requested) * 1000, 1),
            "lag_ms": round((at - started - offset) * 1000, 1)}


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
            self.events.append(fault_event(self.started, offset, action, lambda: clear_faults() if action == "clear"
                                           else apply_fault(action)))

    def finish(self):
        self.stop_event.set()
        self.join(timeout=5)
        return self.events


# ---------------------------------------------------------------------------------------------------- metrics

def series(metrics, name, keys):
    out = {}
    for labels, val in metrics.get(name, []):
        key = "|".join(labels.get(k, "") for k in keys)
        out[key] = out.get(key, 0) + val
    return out


def counters():
    m = bl.scrape()
    return {
        "attempts": series(m, "triprush_supplier_http_attempts_total", ("operation", "result")),
        "rejections": series(m, "triprush_supplier_resilience_rejections_total", ("operation", "reason")),
        "transitions": series(m, "triprush_supplier_circuit_transitions_total", ("operation", "from", "to")),
        "server_detail_requests": bl.value(m, "http_server_requests_seconds_count", uri="/stays/{stayId}/detail"),
    }


def delta(before, after):
    out = {}
    for key, value in after.items():
        if isinstance(value, dict):
            prior = before.get(key, {})
            out[key] = {k: v - prior.get(k, 0) for k, v in value.items() if v - prior.get(k, 0)}
        else:
            out[key] = value - before.get(key, 0)
    return out


def optional(m, name, **labels):
    return bl.value(m, name, **labels) if name in m else None


def gauges(m):
    return {
        "hikari_active": bl.value(m, "hikaricp_connections_active"),
        "hikari_pending": bl.value(m, "hikaricp_connections_pending"),
        "supplier_pool_leased": bl.value(m, "triprush_supplier_http_pool", state="leased"),
        "supplier_pool_pending": bl.value(m, "triprush_supplier_http_pool", state="pending"),
        "supplier_pool_max": bl.value(m, "triprush_supplier_http_pool", state="max"),
        "tomcat_busy": bl.value(m, "tomcat_threads_busy_threads"),
        "tomcat_max": bl.value(m, "tomcat_threads_config_max_threads"),
        "process_cpu": bl.value(m, "process_cpu_usage"),
        "jvm_live_threads": bl.value(m, "jvm_threads_live_threads"),
        "circuit_offers": optional(m, "triprush_supplier_circuit_state", operation="offers"),
        "bulkhead_available": optional(m, "triprush_supplier_bulkhead_available"),
        "bulkhead_max": optional(m, "triprush_supplier_bulkhead_max"),
        "attempts_total": bl.value(m, "triprush_supplier_http_attempts_total"),
        "rejections_total": bl.value(m, "triprush_supplier_resilience_rejections_total"),
    }


class Sampler(threading.Thread):
    def __init__(self):
        super().__init__(daemon=True)
        self.samples = []
        self.stop_event = threading.Event()

    def run(self):
        while not self.stop_event.is_set():
            try:
                self.samples.append(dict(t=round(time.time(), 1), **gauges(bl.scrape())))
            except OSError as error:
                self.samples.append({"t": round(time.time(), 1), "error": type(error).__name__})
            self.stop_event.wait(2)

    def finish(self):
        self.stop_event.set()
        self.join(timeout=5)
        return self.samples


def drain(k6_finished):
    """Seconds after k6 exit until pool leases, bulkhead permits and busy Tomcat threads are back to idle."""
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
                and g["tomcat_busy"] <= 1)
        if idle:
            return {"idle": True, "seconds_after_k6": round(time.time() - k6_finished, 2), "state": g}
        time.sleep(0.2)
    return {"idle": False, "seconds_after_k6": None, "state": last}


# ---------------------------------------------------------------------------------------------------- runs

def configure(group, detail_overall="5s"):
    env = dict(os.environ, TRIPRUSH_PERF_PROFILE=GROUPS[group], TRIPRUSH_PERF_DETAIL_OVERALL=detail_overall,
               TRIPRUSH_PERF_PRICE_CHECK_OVERALL="5s" if detail_overall == "5s" else "850ms")
    bl.run(bl.COMPOSE + ["up", "-d", "--force-recreate", "--no-deps", "app"], env=env, capture_output=True)
    bl.wait_app()
    m = bl.scrape()
    has_breaker = "triprush_supplier_circuit_state" in m
    has_bulkhead = "triprush_supplier_bulkhead_available" in m
    if (has_breaker, has_bulkhead) != (group >= 3, group == 4):
        raise SystemExit(f"group {group} not applied: breaker={has_breaker} bulkhead={has_bulkhead}")
    return {"profile": GROUPS[group] or "(default)", "detail_overall": detail_overall,
            "price_check_overall": env["TRIPRUSH_PERF_PRICE_CHECK_OVERALL"],
            "breaker_metrics": has_breaker, "bulkhead_metrics": has_bulkhead}


OUTCOMES = ("offers_available", "offers_sold_out", "offers_unknown", "reviews_unavailable", "status_200",
            "status_503_stay", "status_other")


def measure_view(summary):
    view = bl.measure_view(summary, DURATION)
    metrics = summary["metrics"]
    for name in OUTCOMES:
        view[name] = (metrics.get(name + "{scenario:measure}") or {}).get("count", 0)
    return view


def k6(scenario, summary_path):
    fault = {"latency": "latency", "deadline": "latency", "recovery": "recovery"}.get(scenario, "failure")
    env = dict(os.environ, RATE=str(RATE), WARMUP_SECONDS=str(WARMUP), DURATION_SECONDS=str(DURATION),
               IDS_FILE=str(bl.WORK / "k6-stay-ids.json"), TARGET=bl.APP, FAULT=fault)
    clear_faults()
    before = counters()
    sampler = Sampler()
    sampler.start()
    started = time.time()
    scheduler = FaultScheduler(scenario, started)
    scheduler.start()
    result = subprocess.run(["k6", "run", "--quiet", "--summary-export", str(summary_path),
                             str(bl.PERF / "k6" / "detail-resilience.js")], cwd=ROOT, env=env,
                            capture_output=True, text=True)
    finished = time.time()
    events = scheduler.finish()
    drained = drain(finished)
    samples = sampler.finish()
    after = counters()
    clear_faults()
    return {
        "k6_exit": result.returncode, "k6_stderr_tail": result.stderr[-2000:],
        "started_at": dt.datetime.fromtimestamp(started, dt.timezone.utc).isoformat(timespec="seconds"),
        "started_epoch": round(started, 3), "finished_epoch": round(finished, 3),
        "fault_events": events, "drain": drained, "counters_delta": delta(before, after), "samples": samples,
        "summary": json.loads(summary_path.read_text()),
    }


def circuit_timeline(samples, started):
    """State changes of the offers circuit from the 2s samples (0 CLOSED, 1 OPEN, 2 HALF_OPEN)."""
    names = {0: "CLOSED", 1: "OPEN", 2: "HALF_OPEN"}
    out, last = [], None
    for s in samples:
        state = s.get("circuit_offers")
        if state is None or state == last:
            continue
        out.append({"offset_s": round(s["t"] - started, 1), "state": names.get(int(state), state)})
        last = state
    return out


def saturation(samples, started):
    good = [s for s in samples if "error" not in s]
    measure = [s for s in good if s["t"] >= started + WARMUP]
    if not measure:
        return {"samples": len(good), "measure_samples": 0}
    share = lambda key: round(sum(1 for s in measure if s[key] > 0) / len(measure), 3)
    bulkhead = [s["bulkhead_available"] for s in measure if s["bulkhead_available"] is not None]
    return {
        "samples": len(good), "measure_samples": len(measure),
        "supplier_pool_leased_peak": max(s["supplier_pool_leased"] for s in measure),
        "supplier_pool_pending_share": share("supplier_pool_pending"),
        "tomcat_busy_peak": max(s["tomcat_busy"] for s in measure),
        "tomcat_busy_median": statistics.median(s["tomcat_busy"] for s in measure),
        "hikari_pending_share": share("hikari_pending"),
        "process_cpu_mean": round(statistics.fmean(s["process_cpu"] for s in measure), 3),
        "jvm_live_threads_peak": max(s["jvm_live_threads"] for s in measure),
        "bulkhead_min_available": min(bulkhead) if bulkhead else None,
    }


HOST_LOAD_LIMIT = 6.0      # 1-min load average on the 10-core host before a run may start
HOST_WAIT_LIMIT_S = 900


def host_state():
    """Power source, Low Power Mode and load: the host runs app, DB, supplier and k6, so it is part of the setup."""
    batt = subprocess.run(["pmset", "-g", "batt"], capture_output=True, text=True).stdout
    custom = subprocess.run(["pmset", "-g"], capture_output=True, text=True).stdout
    low = next((line.split()[-1] for line in custom.splitlines() if "lowpowermode" in line), None)
    load = subprocess.run(["sysctl", "-n", "vm.loadavg"], capture_output=True, text=True).stdout.split()
    return {"power": "AC" if "AC Power" in batt else "battery", "low_power_mode": low,
            "loadavg_1m": float(load[1]), "at": round(time.time(), 1)}


def quiet_host(run_id):
    """Refuse battery power and Low Power Mode; wait (bounded) until background load settles."""
    waited = 0
    while True:
        state = host_state()
        if state["power"] != "AC":
            raise SystemExit(f"{run_id}: host on battery; runs require AC power (sleep/throttling invalidated runs)")
        if state["low_power_mode"] not in (None, "0"):
            raise SystemExit(f"{run_id}: macOS Low Power Mode is on; it throttles the CPU shared by app, DB and k6")
        if state["loadavg_1m"] <= HOST_LOAD_LIMIT:
            return dict(state, waited_s=waited)
        if waited >= HOST_WAIT_LIMIT_S:
            raise SystemExit(f"{run_id}: host load {state['loadavg_1m']} stayed above {HOST_LOAD_LIMIT} for "
                             f"{HOST_WAIT_LIMIT_S}s; close other workloads and --resume")
        if waited == 0:
            log(f"{run_id}: host load {state['loadavg_1m']} > {HOST_LOAD_LIMIT}, waiting")
        time.sleep(15)
        waited += 15


def run_one(scenario, group, rep, detail_overall="5s"):
    run_id = f"{scenario}-g{group}-r{rep}"
    summary_path = RUNS / f"{run_id}-summary.json"
    host_before = quiet_host(run_id)
    config = configure(group, detail_overall)
    log(f"{run_id}: group {group} ({config['profile']}, detail deadline {detail_overall}), {RATE} req/s, "
        f"faults {timeline(scenario)}")
    result = k6(scenario, summary_path)
    view = measure_view(result["summary"])
    reasons = []
    if result["k6_exit"] != 0:
        reasons.append(f"k6_exit_{result['k6_exit']}")
    if view["dropped"] > 0:
        reasons.append("k6_dropped")
    if view["achieved_rate"] < RATE * RATE_TOLERANCE:
        reasons.append("rate_not_reached")
    if view["checks_rate"] < 1:
        reasons.append("contract_checks")
    if len(result["fault_events"]) != len(timeline(scenario)) or any(e["lag_ms"] > 1000 for e in result["fault_events"]):
        reasons.append("fault_schedule")
    if not result["drain"]["idle"]:
        reasons.append("resources_not_drained")
    # 9.1: the circuit starts each comparison CLOSED. A cold-start trip during the warm-up that has not recovered by
    # the measure start would compare a pre-opened circuit, so the run is invalid (the trip itself is recorded).
    measure_start = result["started_epoch"] + WARMUP
    before_measure = [s for s in result["samples"] if "error" not in s and s["t"] <= measure_start]
    state_at_start = before_measure[-1].get("circuit_offers") if before_measure else None
    if group >= 3 and state_at_start != 0:
        reasons.append("circuit_not_closed_at_measure_start")
    (RUNS / f"{run_id}-samples.json").write_text(json.dumps(result["samples"]) + "\n")
    record = {
        "run": run_id, "scenario": scenario, "group": group, "group_name": GROUP_NAMES[group], "rep": rep,
        "config": config, "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "host": {"before": host_before, "after": host_state()},
        "started_at": result["started_at"], "k6_exit": result["k6_exit"], "k6_stderr_tail": result["k6_stderr_tail"],
        "valid": not reasons, "reasons": reasons, "k6": view,
        "saturation": saturation(result["samples"], result["started_epoch"]),
        "fault_events": [dict(e, offset_actual_s=round(e["at"] - result["started_epoch"], 2))
                         for e in result["fault_events"]],
        "circuit_offers_timeline": circuit_timeline(result["samples"], result["started_epoch"]),
        "circuit_offers_at_measure_start": state_at_start,
        "drain": result["drain"], "counters_delta": result["counters_delta"],
        "summary_file": f"runs/{run_id}-summary.json", "summary_sha256": bl.sha256(summary_path),
        "samples_file": f"runs/{run_id}-samples.json",
    }
    (RUNS / f"{run_id}.json").write_text(json.dumps(record, indent=2) + "\n")
    attempts = sum(result["counters_delta"]["attempts"].values())
    rejections = sum(result["counters_delta"]["rejections"].values())
    log(f"{run_id}: p50={view['p50_ms']:.1f} p95={view['p95_ms']:.1f} p99={view['p99_ms']:.1f}ms "
        f"rate={view['achieved_rate']} dropped={view['dropped']} unknown={view['offers_unknown']} "
        f"available={view['offers_available']} 503={view['status_503_stay']} other={view['status_other']} "
        f"attempts={attempts:.0f} rejections={rejections:.0f} drain={result['drain']['seconds_after_k6']}s "
        f"-> {'valid' if not reasons else reasons}")
    return record


def plan(reps, only):
    """Run list with the group order rotated per repetition (9.1 실험군 순서 교차)."""
    runs = []
    for rep in range(1, reps + 1):
        rotate = (rep - 1) % 4
        order = [1, 2, 3, 4][rotate:] + [1, 2, 3, 4][:rotate]
        for scenario in ("latency", "fail503"):
            runs += [(scenario, g, rep, "5s") for g in order]
        runs += [("recovery", g, rep, "5s") for g in order if g >= 3]
        runs.append(("deadline", 1, rep, "1000ms"))
    runs += [("fail429", g, 1, "5s") for g in (1, 2, 3, 4)]
    runs += [("contract", g, 1, "5s") for g in (1, 2, 3, 4)]
    return [r for r in runs if not only or r[0] in only]


def summarize():
    records = [json.loads(p.read_text()) for p in sorted(RUNS.glob("*-r[0-9].json"))]
    table = {}
    for r in records:
        table.setdefault(f"{r['scenario']}|g{r['group']}", []).append(r)
    cells = {}
    for key, items in sorted(table.items()):
        items.sort(key=lambda r: r["rep"])
        pick = lambda f: [f(r) for r in items]
        p95 = [r["k6"]["p95_ms"] for r in items if r["valid"]]
        cells[key] = {
            "runs": pick(lambda r: r["run"]), "valid_runs": sum(1 for r in items if r["valid"]),
            "p50_ms": pick(lambda r: r["k6"]["p50_ms"]), "p95_ms": pick(lambda r: r["k6"]["p95_ms"]),
            "p99_ms": pick(lambda r: r["k6"]["p99_ms"]),
            "p95_ms_median_valid": statistics.median(p95) if p95 else None,
            "requests": pick(lambda r: r["k6"]["requests"]),
            **{name: pick(lambda r, n=name: r["k6"][n]) for name in OUTCOMES},
            "supplier_attempts": pick(lambda r: round(sum(r["counters_delta"]["attempts"].values()))),
            "rejections": pick(lambda r: {k: round(v) for k, v in r["counters_delta"]["rejections"].items()}),
            "transitions": pick(lambda r: {k: round(v) for k, v in r["counters_delta"]["transitions"].items()}),
            "supplier_pool_leased_peak": pick(lambda r: r["saturation"].get("supplier_pool_leased_peak")),
            "tomcat_busy_peak": pick(lambda r: r["saturation"].get("tomcat_busy_peak")),
            "drain_seconds": pick(lambda r: r["drain"]["seconds_after_k6"]),
            "reasons": pick(lambda r: r["reasons"]),
        }
    manifest = {
        "experiment": "phase2-resilience", "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "note": "Per-run values in rep order; p95 is never averaged. Counter deltas include the warm-up "
                "(normal supplier) and the post-run drain.",
        "environment": "environment.json", "seed_manifest": "seed-manifest.json",
        "runs": len(records), "valid_runs": sum(1 for r in records if r["valid"]), "cells": cells,
    }
    (EVIDENCE / "results.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def environment():
    env = bl.environment()
    env["app_config"] = {
        "comparison_groups": GROUP_NAMES,
        "profiles": {g: (p or "(default application.properties)") for g, p in GROUPS.items()},
        "detail_cache": "OFF", "execution": "sequential", "retry": "OFF",
        "supplier_http": {"safe(1)": {"lease_ms": 100, "connect_ms": 200, "response_ms": 3000},
                          "target(2-4)": {"lease_ms": 25, "connect_ms": 50, "response_ms": 425}, "pool_max": 50},
        "circuit_breaker(3-4)": {"window": "COUNT_BASED 20", "minimum_calls": 10, "failure_rate": 50,
                                 "slow_call_ms": 400, "slow_rate": 50, "open_wait_s": 10, "half_open_calls": 3,
                                 "per_operation": True},
        "bulkhead(4)": {"type": "SemaphoreBulkhead", "max_concurrent": 12, "max_wait_ms": 0, "shared": True},
        "deadline": {"overall_s": 5, "variant_detail_overall_ms": 1000, "supplier_stage_s": 4, "stay_ms": 200,
                     "review_ms": 150, "reserve_ms": 100},
    }
    env["workload"]["k6_script"] = "perf/k6/detail-resilience.js"
    env["faults"] = {k: fault_mapping(k) for k in ("latency", "fail503", "fail429", "contract")}
    return env


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--only", default="")
    parser.add_argument("--resume", action="store_true", help="skip runs whose record already exists")
    parser.add_argument("--keep-stack", action="store_true")
    parser.add_argument("--smoke", metavar="DIR", help="diagnostic run: evidence to DIR (default 10s + 20s)")
    parser.add_argument("--warmup", type=int, help="with --smoke: warm-up seconds")
    parser.add_argument("--duration", type=int, help="with --smoke: measure seconds")
    parser.add_argument("--groups", default="", help="with --smoke: restrict groups, e.g. 3,4")
    args = parser.parse_args()
    only = {s for s in args.only.split(",") if s}
    groups = {int(g) for g in args.groups.split(",") if g}
    if args.smoke:
        global EVIDENCE, RUNS, WARMUP, DURATION
        EVIDENCE = Path(args.smoke)
        RUNS = EVIDENCE / "runs"
        WARMUP, DURATION = args.warmup or 10, args.duration or 20
    elif args.warmup or args.duration or groups:
        raise SystemExit("--warmup/--duration/--groups are diagnostic options and require --smoke")
    RUNS.mkdir(parents=True, exist_ok=True)
    bl.prepare()
    clear_faults()
    if not args.resume or not (EVIDENCE / "environment.json").exists():
        (EVIDENCE / "environment.json").write_text(json.dumps(environment(), indent=2) + "\n")
        (EVIDENCE / "seed-manifest.json").write_text((bl.WORK / "seed-manifest.json").read_text())
    todo = [r for r in plan(args.reps, only) if not groups or r[1] in groups]
    log(f"{len(todo)} runs planned")
    for index, (scenario, group, rep, overall) in enumerate(todo, 1):
        run_id = f"{scenario}-g{group}-r{rep}"
        if args.resume and (RUNS / f"{run_id}.json").exists():
            log(f"[{index}/{len(todo)}] {run_id}: already recorded, skipped")
            continue
        log(f"[{index}/{len(todo)}] {run_id}")
        run_one(scenario, group, rep, overall)
    manifest = summarize()
    log(f"done: {manifest['valid_runs']}/{manifest['runs']} valid runs -> {EVIDENCE / 'results.json'}")
    if not args.keep_stack:
        bl.run(bl.COMPOSE + ["down", "-v"], capture_output=True)


if __name__ == "__main__":
    main()
