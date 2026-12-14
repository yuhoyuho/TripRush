#!/usr/bin/env python3
"""Phase 3 Hot Key Test runner (PROJECT_PLAN 9.2 Hot Key Test, 9.3 Caffeine OFF <-> ON, CACHE_POLICY).

Same environment, seed, arrival model (R=110 req/s) and 60s warm-up + 180s measure as Phases 1-2. The resilience
configuration is fixed to comparison group 4 (profile cg4, the Phase 2 candidate), sequential, normal supplier.
Only the detail cache changes: OFF (TRIPRUSH_CATALOG_CACHE_ENABLED=false) or ON (5m, 10,000, stats).
95% of iterations request one popular stay (HOT_ID), every 20th takes the next stay of the fixed shuffled order.

Counters are snapshotted at the measure start (60s after k6 starts) and after k6 ends, so the cache-related deltas
cover the measure window plus the end of the last requests: database loads by result, Caffeine hit/miss/eviction,
and MySQL's global Com_select (every SELECT the server executed, stay and review reads alike).
The app is recreated per run (cold cache, 9.1 초기 상태 재설정); group order alternates per repetition.

Usage: python3 perf/cache.py [--reps 3] [--resume]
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
EVIDENCE = ROOT / "docs" / "experiments" / "phase3"
RUNS = EVIDENCE / "hotkey"
RATE = 110
WARMUP = 60
DURATION = 180
HOT_ID = 1
GROUPS = {"off": "false", "on": "true"}
MYSQL = bl.COMPOSE + ["exec", "-T", "mysql", "mysql", "-uroot", "-ptriprush-local-experiment-root", "-N", "-B", "-e"]


def com_select():
    out = subprocess.run(MYSQL + ["show global status like 'Com_select'"], cwd=ROOT, capture_output=True,
                         text=True, check=True).stdout.split()
    return int(out[-1])


def counters():
    m = bl.scrape()
    return {
        "loads": rs.series(m, "triprush_catalog_stay_loads_total", ("result",)),
        "cache_gets": rs.series(m, "cache_gets_total", ("result",)),
        "cache_evictions": bl.value(m, "cache_evictions_total") if "cache_evictions_total" in m else None,
        "max_concurrent_loads": bl.value(m, "triprush_catalog_stay_loads_inflight_max"),
        "server_detail_requests": bl.value(m, "http_server_requests_seconds_count", uri="/stays/{stayId}/detail"),
        "com_select": com_select(),
    }


def delta(before, after):
    out = rs.delta({k: v for k, v in before.items() if v is not None and k != "max_concurrent_loads"},
                   {k: v for k, v in after.items() if v is not None and k != "max_concurrent_loads"})
    out["max_concurrent_loads_since_start"] = after["max_concurrent_loads"]
    return out


def configure(group):
    env = dict(os.environ, TRIPRUSH_PERF_PROFILE="cg4", TRIPRUSH_PERF_DETAIL_OVERALL="5s",
               TRIPRUSH_PERF_PRICE_CHECK_OVERALL="5s", TRIPRUSH_PERF_CACHE_ENABLED=GROUPS[group])
    bl.run(bl.COMPOSE + ["up", "-d", "--force-recreate", "--no-deps", "app"], env=env, capture_output=True)
    bl.wait_app()
    m = bl.scrape()
    has_cache = any(labels.get("cache") == "stayDetail" for labels, _ in m.get("cache_gets_total", []))
    if has_cache != (group == "on") or "triprush_supplier_bulkhead_available" not in m:
        raise SystemExit(f"group {group} not applied: cache metrics={has_cache}")
    return {"profile": "cg4", "detail_cache": group.upper(), "cache_metrics": has_cache}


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


def run_one(group, rep):
    run_id = f"hotkey-{group}-r{rep}"
    summary_path = RUNS / f"{run_id}-summary.json"
    host_before = rs.quiet_host(run_id)
    config = configure(group)
    bl.log(f"{run_id}: cache {group}, cg4, {RATE} req/s, hot stay {HOT_ID} 95%")
    env = dict(os.environ, RATE=str(RATE), WARMUP_SECONDS=str(WARMUP), DURATION_SECONDS=str(DURATION),
               IDS_FILE=str(bl.WORK / "k6-stay-ids.json"), TARGET=bl.APP, HOT_ID=str(HOT_ID))
    rs.clear_faults()
    sampler = rs.Sampler()
    sampler.start()
    started = time.time()
    snapshot = Snapshot(started + WARMUP)
    snapshot.start()
    result = subprocess.run(["k6", "run", "--quiet", "--summary-export", str(summary_path),
                             str(bl.PERF / "k6" / "detail-hotkey.js")], cwd=ROOT, env=env,
                            capture_output=True, text=True)
    finished = time.time()
    after = counters()
    drained = rs.drain(finished)
    samples = sampler.finish()
    snapshot.join(timeout=10)
    summary = json.loads(summary_path.read_text())
    view = bl.measure_view(summary, DURATION)
    view["hot_requests"] = (summary["metrics"].get("hot_requests{scenario:measure}") or {}).get("count", 0)
    view["failed_rate"] = view["failed_rate"] or 0
    counters_delta = delta(snapshot.value, after)
    gets = counters_delta.get("cache_gets", {})
    hits, misses = gets.get("hit", 0), gets.get("miss", 0)
    cache = {
        "hits": hits, "misses": misses,
        "hit_rate": round(hits / (hits + misses), 4) if hits + misses else None,
        "evictions": counters_delta.get("cache_evictions"),
        "db_loads": {k: round(v) for k, v in counters_delta["loads"].items()},
        "db_loads_total": round(sum(counters_delta["loads"].values())),
        "com_select": counters_delta["com_select"],
        "max_concurrent_loads_since_start": counters_delta["max_concurrent_loads_since_start"],
    }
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
    (RUNS / f"{run_id}-samples.json").write_text(json.dumps(samples) + "\n")
    record = {
        "run": run_id, "group": group, "rep": rep, "config": config, "rate": RATE, "warmup_seconds": WARMUP,
        "measure_seconds": DURATION, "hot_id": HOT_ID, "hot_share": 0.95,
        "host": {"before": host_before, "after": rs.host_state()},
        "started_at": rs.dt.datetime.fromtimestamp(started, rs.dt.timezone.utc).isoformat(timespec="seconds"),
        "k6_exit": result.returncode, "k6_stderr_tail": result.stderr[-2000:],
        "valid": not reasons, "reasons": reasons, "k6": view, "cache": cache,
        "snapshot_offset_s": round(snapshot.taken_at - started, 2) if snapshot.taken_at else None,
        "saturation": rs.saturation(samples, started), "drain": drained, "counters_delta": counters_delta,
        "summary_file": f"hotkey/{run_id}-summary.json", "summary_sha256": bl.sha256(summary_path),
        "samples_file": f"hotkey/{run_id}-samples.json",
    }
    (RUNS / f"{run_id}.json").write_text(json.dumps(record, indent=2) + "\n")
    bl.log(f"{run_id}: p50={view['p50_ms']:.1f} p95={view['p95_ms']:.1f} p99={view['p99_ms']:.1f}ms "
           f"rate={view['achieved_rate']} dropped={view['dropped']} hit_rate={cache['hit_rate']} "
           f"db_loads={cache['db_loads_total']} com_select={cache['com_select']} "
           f"-> {'valid' if not reasons else reasons}")
    return record


def plan(reps):
    runs = []
    for rep in range(1, reps + 1):
        order = ["off", "on"] if rep % 2 == 1 else ["on", "off"]
        runs += [(g, rep) for g in order]
    return runs


def summarize():
    records = [json.loads(p.read_text()) for p in sorted(RUNS.glob("hotkey-*-r[0-9].json"))]
    cells = {}
    for group in GROUPS:
        items = sorted((r for r in records if r["group"] == group), key=lambda r: r["rep"])
        pick = lambda f: [f(r) for r in items]
        valid_p95 = [r["k6"]["p95_ms"] for r in items if r["valid"]]
        valid_p99 = [r["k6"]["p99_ms"] for r in items if r["valid"]]
        cells[group] = {
            "runs": pick(lambda r: r["run"]), "valid_runs": sum(1 for r in items if r["valid"]),
            "p50_ms": pick(lambda r: r["k6"]["p50_ms"]), "p95_ms": pick(lambda r: r["k6"]["p95_ms"]),
            "p99_ms": pick(lambda r: r["k6"]["p99_ms"]),
            "p95_ms_median_valid": statistics.median(valid_p95) if valid_p95 else None,
            "p99_ms_median_valid": statistics.median(valid_p99) if valid_p99 else None,
            "requests": pick(lambda r: r["k6"]["requests"]),
            "hit_rate": pick(lambda r: r["cache"]["hit_rate"]),
            "db_loads": pick(lambda r: r["cache"]["db_loads_total"]),
            "com_select": pick(lambda r: r["cache"]["com_select"]),
            "evictions": pick(lambda r: r["cache"]["evictions"]),
            "max_concurrent_loads_since_start": pick(lambda r: r["cache"]["max_concurrent_loads_since_start"]),
            "partial_rate": pick(lambda r: r["k6"]["partial_rate"]),
            "reasons": pick(lambda r: r["reasons"]),
        }
    manifest = {
        "experiment": "phase3-hotkey", "rate": RATE, "warmup_seconds": WARMUP, "measure_seconds": DURATION,
        "hot_id": HOT_ID, "hot_share": 0.95, "resilience_profile": "cg4", "execution": "sequential",
        "note": "Per-run values in rep order; p95 is never averaged. Cache and SQL deltas run from the measure start "
                "snapshot to k6 exit.",
        "environment": "environment.json", "seed_manifest": "seed-manifest.json",
        "runs": len(records), "valid_runs": sum(1 for r in records if r["valid"]), "cells": cells,
    }
    (EVIDENCE / "hotkey-results.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def environment():
    env = bl.environment()
    env["app_config"] = {
        "comparison": "Caffeine OFF <-> ON (9.3); everything else fixed",
        "resilience": "comparison group 4 (cg4): target HTTP 25/50/425ms, circuit breaker, bulkhead 12",
        "execution": "sequential", "retry": "OFF",
        "detail_cache_on": {"expire_after_write": "5m", "maximum_size": 10000, "record_stats": True,
                            "loading": "Cache.get(key, loader)"},
        "deadline": {"overall_s": 5, "supplier_stage_s": 4, "stay_ms": 200, "review_ms": 150, "reserve_ms": 100},
    }
    env["workload"]["k6_script"] = "perf/k6/detail-hotkey.js"
    env["workload"]["hot_key"] = {"hot_id": HOT_ID, "share": 0.95,
                                  "rest": "every 20th iteration: next id of the fixed shuffled order"}
    return env


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--keep-stack", action="store_true")
    parser.add_argument("--smoke", metavar="DIR", help="diagnostic run to DIR with 10s + 20s")
    args = parser.parse_args()
    global EVIDENCE, RUNS, WARMUP, DURATION
    if args.smoke:
        EVIDENCE = Path(args.smoke)
        RUNS = EVIDENCE / "hotkey"
        WARMUP, DURATION = 10, 20
        # Diagnostic only: record the host state without refusing battery power (smoke runs are never evidence).
        rs.quiet_host = lambda run_id: dict(rs.host_state(), waited_s=0, smoke=True)
    RUNS.mkdir(parents=True, exist_ok=True)
    bl.prepare()
    rs.clear_faults()
    if not args.resume or not (EVIDENCE / "environment.json").exists():
        (EVIDENCE / "environment.json").write_text(json.dumps(environment(), indent=2) + "\n")
        (EVIDENCE / "seed-manifest.json").write_text((bl.WORK / "seed-manifest.json").read_text())
    todo = plan(1 if args.smoke else args.reps)
    for index, (group, rep) in enumerate(todo, 1):
        run_id = f"hotkey-{group}-r{rep}"
        if args.resume and (RUNS / f"{run_id}.json").exists():
            bl.log(f"[{index}/{len(todo)}] {run_id}: already recorded, skipped")
            continue
        bl.log(f"[{index}/{len(todo)}] {run_id}")
        run_one(group, rep)
    manifest = summarize()
    bl.log(f"done: {manifest['valid_runs']}/{manifest['runs']} valid runs")
    if not args.keep_stack:
        bl.run(bl.COMPOSE + ["down", "-v"], capture_output=True)


if __name__ == "__main__":
    main()
