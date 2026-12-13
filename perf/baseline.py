#!/usr/bin/env python3
"""Phase 1 baseline experiment runner (PROJECT_PLAN 9.1-9.3, PERFORMANCE_PLAN).

Comparison group 1 (sequential safe baseline): safe HTTP profile, circuit breaker and bulkhead OFF, sequential calls,
detail cache OFF, common experiment deadline (overall 5s, supplier stage 4s).

  1. Build the jar, generate the deterministic seed and start perf/compose.yaml from a clean state.
  2. R exploration: 10 req/s, then +10 req/s per step. A step is stable only if k6 shows no drops, no failed
     requests, all checks passing and the target rate reached, latency has not grown into queueing, and no pool,
     thread or CPU saturation is sampled. R is the last stable step before the first unstable one.
  3. Baseline: three runs at R (app restarted before each), 60s warm-up + 180s measurement.
  4. Evidence goes to docs/experiments/phase1/ (raw k6 summaries, sampled metrics, manifest).

Usage: python3 perf/baseline.py [--step-seconds 20] [--max-rate 1000]
"""
import argparse
import datetime as dt
import hashlib
import json
import os
import platform
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PERF = ROOT / "perf"
WORK = ROOT / "build" / "perf"
EVIDENCE = ROOT / "docs" / "experiments" / "phase1"
COMPOSE = ["docker", "compose", "-f", str(PERF / "compose.yaml")]
APP = "http://localhost:18080"
JAVA21 = os.environ.get("TRIPRUSH_JAVA21_HOME") or subprocess.run(
    ["/usr/libexec/java_home", "-v", "21"], capture_output=True, text=True).stdout.strip()

# Stability rule thresholds (documented in docs/experiments/phase1/README.md).
RATE_TOLERANCE = 0.98          # achieved measure rate >= 98% of target
LATENCY_GROWTH = 2.0           # p95 <= max(2 x reference p95, reference p95 + 100ms)
LATENCY_SLACK_MS = 100.0
PENDING_SHARE = 0.2            # pool pending > 0 in >= 20% of samples means saturation
THREAD_SHARE = 0.9             # busy Tomcat threads >= 90% of max in any sample
CPU_MEAN = 0.85                # mean process CPU (normalized to the container's CPUs)
PARTIAL_RATE = 0.001           # partial responses (valid, 9.4) above 0.1% mean an optional stage is starved


def log(message):
    print(f"[{dt.datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


def run(argv, **kwargs):
    return subprocess.run(argv, check=True, cwd=ROOT, **kwargs)


def http_get(url, timeout=5):
    with urllib.request.urlopen(url, timeout=timeout) as response:
        return response.status, response.read().decode()


def wait_app(timeout=180):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            status, body = http_get(APP + "/actuator/health")
            if status == 200 and '"UP"' in body:
                return
        except OSError:
            pass
        time.sleep(1)
    raise SystemExit("app did not become healthy")


METRIC = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{.*\})?\s+([-+0-9.eE]+|NaN)$')


def scrape():
    _, text = http_get(APP + "/actuator/prometheus")
    metrics = {}
    for line in text.splitlines():
        match = METRIC.match(line)
        if match:
            labels = dict(re.findall(r'(\w+)="([^"]*)"', match.group(2) or ""))
            metrics.setdefault(match.group(1), []).append((labels, float(match.group(3))))
    return metrics


def value(metrics, name, **labels):
    total = 0.0
    for item_labels, item_value in metrics.get(name, []):
        if all(item_labels.get(k) == v for k, v in labels.items()):
            total += item_value
    return total


def mysql_com_select():
    out = subprocess.run(COMPOSE + ["exec", "-T", "mysql", "mysql", "-uroot", "-ptriprush-local-experiment-root",
                                    "-N", "-e", "SHOW GLOBAL STATUS LIKE 'Com_select'"],
                         cwd=ROOT, capture_output=True, text=True, check=True).stdout.split()
    return int(out[-1])


class Sampler(threading.Thread):
    """Samples saturation gauges every 2s while a k6 run is active."""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples = []
        self.stop_event = threading.Event()

    def run(self):
        while not self.stop_event.is_set():
            try:
                m = scrape()
                self.samples.append({
                    "t": round(time.time(), 1),
                    "hikari_active": value(m, "hikaricp_connections_active"),
                    "hikari_pending": value(m, "hikaricp_connections_pending"),
                    "hikari_max": value(m, "hikaricp_connections_max"),
                    "supplier_pool_leased": value(m, "triprush_supplier_http_pool", state="leased"),
                    "supplier_pool_pending": value(m, "triprush_supplier_http_pool", state="pending"),
                    "supplier_pool_max": value(m, "triprush_supplier_http_pool", state="max"),
                    "tomcat_busy": value(m, "tomcat_threads_busy_threads"),
                    "tomcat_max": value(m, "tomcat_threads_config_max_threads"),
                    "process_cpu": value(m, "process_cpu_usage"),
                    "jvm_live_threads": value(m, "jvm_threads_live_threads"),
                })
            except OSError as error:
                self.samples.append({"t": round(time.time(), 1), "error": type(error).__name__})
            self.stop_event.wait(2)

    def finish(self):
        self.stop_event.set()
        self.join(timeout=5)
        return self.samples


def counters():
    m = scrape()
    return {
        "supplier_attempts": value(m, "triprush_supplier_http_attempts_total"),
        "supplier_success": value(m, "triprush_supplier_http_attempts_total", result="success"),
        "server_detail_requests": value(m, "http_server_requests_seconds_count", uri="/stays/{stayId}/detail"),
        "mysql_com_select": mysql_com_select(),
    }


def k6(rate, warmup, duration, summary_path):
    env = dict(os.environ, RATE=str(rate), WARMUP_SECONDS=str(warmup), DURATION_SECONDS=str(duration),
               IDS_FILE=str(WORK / "k6-stay-ids.json"), TARGET=APP)
    sampler = Sampler()
    before = counters()
    sampler.start()
    started = dt.datetime.now(dt.timezone.utc)
    result = subprocess.run(["k6", "run", "--quiet", "--summary-export", str(summary_path),
                             str(PERF / "k6" / "detail-baseline.js")], cwd=ROOT, env=env,
                            capture_output=True, text=True)
    finished = dt.datetime.now(dt.timezone.utc)
    samples = sampler.finish()
    after = counters()
    return {
        "k6_exit": result.returncode,
        "k6_stderr_tail": result.stderr[-2000:],
        "started_at": started.isoformat(timespec="seconds"),
        "finished_at": finished.isoformat(timespec="seconds"),
        "counters_delta": {k: after[k] - before[k] for k in before},
        "samples": samples,
        "summary": json.loads(summary_path.read_text()),
    }


def measure_view(summary, duration):
    metrics = summary["metrics"]

    def metric(name):
        return metrics.get(name + "{scenario:measure}") or {}

    duration_ms = metric("http_req_duration")
    requests = metric("http_reqs").get("count", 0)
    iterations = metric("iterations").get("count", 0)
    return {
        "requests": requests,
        "iterations": iterations,
        "achieved_rate": round(iterations / duration, 2) if duration else 0,
        "dropped": metric("dropped_iterations").get("count", 0),
        "failed_rate": metric("http_req_failed").get("value", metric("http_req_failed").get("rate", 0)),
        "checks_rate": metric("checks").get("value", metric("checks").get("rate", 0)),
        "partial_rate": metric("partial_responses").get("value", 0),
        "p50_ms": duration_ms.get("med"),
        "p90_ms": duration_ms.get("p(90)"),
        "p95_ms": duration_ms.get("p(95)"),
        "p99_ms": duration_ms.get("p(99)"),
        "max_ms": duration_ms.get("max"),
    }


def saturation(samples):
    good = [s for s in samples if "error" not in s]
    if not good:
        return {"samples": 0, "reasons": ["no_metric_samples"]}
    share = lambda key: sum(1 for s in good if s[key] > 0) / len(good)
    cpu_mean = statistics.fmean(s["process_cpu"] for s in good)
    busy_peak = max(s["tomcat_busy"] / s["tomcat_max"] if s["tomcat_max"] else 0 for s in good)
    reasons = []
    if share("hikari_pending") >= PENDING_SHARE:
        reasons.append("db_pool_pending")
    if share("supplier_pool_pending") >= PENDING_SHARE:
        reasons.append("supplier_pool_pending")
    if busy_peak >= THREAD_SHARE:
        reasons.append("tomcat_threads")
    if cpu_mean >= CPU_MEAN:
        reasons.append("app_cpu")
    return {
        "samples": len(good),
        "sample_errors": len(samples) - len(good),
        "hikari_pending_share": round(share("hikari_pending"), 3),
        "hikari_active_peak": max(s["hikari_active"] for s in good),
        "supplier_pool_pending_share": round(share("supplier_pool_pending"), 3),
        "supplier_pool_leased_peak": max(s["supplier_pool_leased"] for s in good),
        "tomcat_busy_peak_ratio": round(busy_peak, 3),
        "process_cpu_mean": round(cpu_mean, 3),
        "process_cpu_peak": round(max(s["process_cpu"] for s in good), 3),
        "reasons": reasons,
    }


def judge(view, sat, target, reference_p95):
    reasons = list(sat["reasons"])
    if view["dropped"] > 0:
        reasons.append("k6_dropped")
    if view["failed_rate"] > 0:
        reasons.append("http_failed")
    if view["checks_rate"] < 1:
        reasons.append("contract_checks")
    if view["partial_rate"] > PARTIAL_RATE:
        reasons.append("partial_rate")
    if view["achieved_rate"] < target * RATE_TOLERANCE:
        reasons.append("rate_not_reached")
    if reference_p95 is not None and view["p95_ms"] is not None:
        limit = max(reference_p95 * LATENCY_GROWTH, reference_p95 + LATENCY_SLACK_MS)
        if view["p95_ms"] > limit:
            reasons.append("latency_growth")
    return reasons


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def source_digest():
    files = subprocess.run(["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z", "src", "build.gradle",
                            "settings.gradle", "gradle.lockfile", "perf"], cwd=ROOT, capture_output=True,
                           check=True).stdout.split(b"\0")
    digest = hashlib.sha256()
    for name in sorted(f for f in files if f):
        digest.update(name + b"\0" + (ROOT / name.decode()).read_bytes())
    return digest.hexdigest()


def prepare():
    log("build jar (JDK 21)")
    run(["./gradlew", "--console=plain", "-q", "bootJar"], env=dict(os.environ, JAVA_HOME=JAVA21))
    WORK.mkdir(parents=True, exist_ok=True)
    jar = next((ROOT / "build" / "libs").glob("triprush-*-SNAPSHOT.jar"))
    shutil.copyfile(jar, WORK / "app.jar")
    log("generate seed")
    run([sys.executable, str(PERF / "seed" / "generate_seed.py"), "--out", str(WORK)], stdout=subprocess.DEVNULL)
    log("start stack from a clean state")
    run(COMPOSE + ["down", "-v", "--remove-orphans"], capture_output=True)
    run(COMPOSE + ["up", "-d"], capture_output=True)
    wait_app()
    log("load seed")
    with open(WORK / "seed.sql", "rb") as seed:
        run(COMPOSE + ["exec", "-T", "mysql", "mysql", "-uroot", "-ptriprush-local-experiment-root", "triprush"],
            stdin=seed, capture_output=True)
    # The first requests of a cold JVM can exceed the 200ms stay budget (503 STAY_DATA_UNAVAILABLE); retry briefly.
    for attempt in range(10):
        try:
            status, body = http_get(APP + "/stays/1/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2")
            smoke = json.loads(body)
            if status == 200 and smoke["offers"]["status"] == "AVAILABLE" and not smoke["partial"]:
                break
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read().decode()
        time.sleep(1)
    else:
        raise SystemExit(f"smoke request failed: {status} {body}")
    log("smoke ok")


def restart_app():
    run(COMPOSE + ["restart", "app"], capture_output=True)
    wait_app()


def environment():
    def out(argv):
        return subprocess.run(argv, cwd=ROOT, capture_output=True, text=True).stdout.strip()

    images = {}
    for service in ("app", "mysql", "wiremock"):
        container = out(COMPOSE + ["ps", "-q", service])
        images[service] = {
            "image": out(["docker", "inspect", "--format", "{{.Config.Image}}", container]),
            "cpus": float(out(["docker", "inspect", "--format", "{{.HostConfig.NanoCpus}}", container]) or 0) / 1e9,
            "memory_bytes": int(out(["docker", "inspect", "--format", "{{.HostConfig.Memory}}", container]) or 0),
        }
    m = scrape()
    return {
        "recorded_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
        "git_head": out(["git", "rev-parse", "HEAD"]),
        "worktree_dirty": bool(out(["git", "status", "--porcelain"])),
        "source_sha256": source_digest(),
        "app_jar_sha256": sha256(WORK / "app.jar"),
        "host": {"os": f"{platform.system()} {platform.release()}", "machine": platform.machine(),
                 "cpu_count": os.cpu_count()},
        "docker": out(["docker", "info", "--format", "{{.ServerVersion}} cpus={{.NCPU}} mem={{.MemTotal}}"]),
        "k6": out(["k6", "version"]),
        "containers": images,
        "jvm": {"max_heap_bytes": value(m, "jvm_memory_max_bytes", area="heap"),
                "available_cpus": value(m, "system_cpu_count")},
        "app_config": {
            "comparison_group": "1. sequential safe baseline",
            "detail_cache": "OFF",
            "circuit_breaker": "OFF", "bulkhead": "OFF", "execution": "sequential",
            "deadline": {"overall_s": 5, "supplier_stage_s": 4, "stay_ms": 200, "review_ms": 150, "reserve_ms": 100},
            "supplier_http": {"lease_ms": 100, "connect_ms": 200, "response_ms": 3000, "pool_max": 50, "retry": "OFF"},
            "db": {"hikari_max": value(m, "hikaricp_connections_max"), "connection_timeout_ms": 250,
                   "query_timeout_s": 1, "socket_timeout_ms": 3000},
            "tomcat_max_threads": value(m, "tomcat_threads_config_max_threads"),
        },
        "workload": {"endpoint": "GET /stays/{stayId}/detail", "query": "checkIn=2027-01-15&checkOut=2027-01-17&guests=2",
                     "order": "build/perf/k6-stay-ids.json (fixed shuffle, seed 20261212)",
                     "supplier_latency_ms": {"50": "80%", "100": "15%", "200": "5%"},
                     "k6_request_timeout": "6s", "executor": "constant-arrival-rate"},
        "seed": json.loads((WORK / "seed-manifest.json").read_text()),
    }


def explore(step_seconds, max_rate):
    out = EVIDENCE / "r-exploration"
    out.mkdir(parents=True, exist_ok=True)
    log("exploration warm-up 60s at 10 req/s (discarded)")
    k6(10, 0, 60, out / "warmup-summary.json")
    steps = []
    reference_p95 = None
    rate = 10
    while rate <= max_rate:
        log(f"step {rate} req/s for {step_seconds}s")
        result = k6(rate, 0, step_seconds, out / f"step-{rate:04d}-summary.json")
        view = measure_view(result["summary"], step_seconds)
        sat = saturation(result["samples"])
        reasons = judge(view, sat, rate, reference_p95)
        if reference_p95 is None:
            reference_p95 = view["p95_ms"]
        step = {"rate": rate, "stable": not reasons, "reasons": reasons, "k6": view, "saturation": sat,
                "counters_delta": result["counters_delta"], "started_at": result["started_at"],
                "k6_exit": result["k6_exit"]}
        (out / f"step-{rate:04d}-samples.json").write_text(json.dumps(result["samples"]) + "\n")
        steps.append(step)
        log(f"  p95={view['p95_ms']:.1f}ms achieved={view['achieved_rate']} dropped={view['dropped']} "
            f"failed={view['failed_rate']} cpu={sat.get('process_cpu_mean')} -> {'stable' if not reasons else reasons}")
        if reasons:
            break
        rate += 10
    stable = [s["rate"] for s in steps if s["stable"]]
    unstable = next((s for s in steps if not s["stable"]), None)
    chosen = stable[-1] if stable else None
    record = {
        "rule": {"start": 10, "increment": 10, "step_seconds": step_seconds, "max_rate": max_rate,
                 "rate_tolerance": RATE_TOLERANCE, "latency_growth": LATENCY_GROWTH,
                 "latency_slack_ms": LATENCY_SLACK_MS, "pending_share": PENDING_SHARE,
                 "thread_share": THREAD_SHARE, "cpu_mean": CPU_MEAN, "partial_rate": PARTIAL_RATE,
                 "reference_p95_ms": reference_p95},
        "steps": steps,
        "first_unstable": None if unstable is None else {"rate": unstable["rate"], "reasons": unstable["reasons"]},
        "cap_reached": unstable is None,
        "R": chosen,
    }
    (out / "exploration.json").write_text(json.dumps(record, indent=2) + "\n")
    return record


def baseline(rate, runs=3, warmup=60, duration=180):
    out = EVIDENCE / "baseline"
    out.mkdir(parents=True, exist_ok=True)
    results = []
    for index in range(1, runs + 1):
        log(f"baseline run {index}/{runs} at {rate} req/s (restart app, warm-up {warmup}s, measure {duration}s)")
        restart_app()
        result = k6(rate, warmup, duration, out / f"run-{index}-summary.json")
        view = measure_view(result["summary"], duration)
        sat = saturation(result["samples"])
        reasons = judge(view, sat, rate, None)
        (out / f"run-{index}-samples.json").write_text(json.dumps(result["samples"]) + "\n")
        delta = result["counters_delta"]
        total_requests = result["summary"]["metrics"]["http_reqs"]["count"]
        results.append({
            "run": index, "rate": rate, "warmup_seconds": warmup, "measure_seconds": duration,
            "started_at": result["started_at"], "finished_at": result["finished_at"], "k6_exit": result["k6_exit"],
            "valid": not reasons and result["k6_exit"] == 0, "reasons": reasons, "k6": view, "saturation": sat,
            "counters_delta": delta, "k6_total_requests": total_requests,
            "per_request": {
                "supplier_attempts": round(delta["supplier_attempts"] / total_requests, 4) if total_requests else None,
                "mysql_selects": round(delta["mysql_com_select"] / total_requests, 4) if total_requests else None,
            },
            "summary_file": f"baseline/run-{index}-summary.json",
            "summary_sha256": sha256(out / f"run-{index}-summary.json"),
        })
        log(f"  p50={view['p50_ms']:.1f} p95={view['p95_ms']:.1f} p99={view['p99_ms']:.1f}ms "
            f"achieved={view['achieved_rate']} dropped={view['dropped']} -> {'valid' if results[-1]['valid'] else reasons}")
    return results


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--step-seconds", type=int, default=20)
    parser.add_argument("--max-rate", type=int, default=1000)
    parser.add_argument("--keep-stack", action="store_true")
    args = parser.parse_args()
    if EVIDENCE.exists():
        # attempt-*/ directories hold earlier rejected attempts and are never removed.
        shutil.rmtree(EVIDENCE / "r-exploration", ignore_errors=True)
        shutil.rmtree(EVIDENCE / "baseline", ignore_errors=True)
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    prepare()
    env = environment()
    (EVIDENCE / "environment.json").write_text(json.dumps(env, indent=2) + "\n")
    shutil.copyfile(WORK / "seed-manifest.json", EVIDENCE / "seed-manifest.json")
    exploration = explore(args.step_seconds, args.max_rate)
    if exploration["R"] is None:
        raise SystemExit("no stable step; R undefined")
    rate = exploration["R"]
    attempts = []
    runs = baseline(rate)
    attempts.append({"rate": rate, "runs": runs})
    # If R itself is not stable for 180s, step back once per failure (recorded, never hidden).
    while not all(r["valid"] for r in runs) and rate > 10 and len(attempts) < 4:
        rate -= 10
        log(f"baseline at {rate + 10} was not stable; stepping back to {rate}")
        shutil.rmtree(EVIDENCE / "baseline", ignore_errors=True)
        runs = baseline(rate)
        attempts.append({"rate": rate, "runs": runs})
    final = attempts[-1]
    p95 = [r["k6"]["p95_ms"] for r in final["runs"]]
    manifest = {
        "experiment": "phase1-baseline",
        "comparison_group": "1. sequential safe baseline",
        "R": final["rate"],
        "R_from_exploration": exploration["R"],
        "exploration": "r-exploration/exploration.json",
        "environment": "environment.json",
        "seed_manifest": "seed-manifest.json",
        "runs": final["runs"],
        "rejected_attempts": [{"rate": a["rate"], "reasons": [r["reasons"] for r in a["runs"]]} for a in attempts[:-1]],
        "aggregate": {
            "note": "Per-run values; p95 is not averaged across runs.",
            "p95_ms_per_run": p95,
            "p95_ms_median": statistics.median(p95),
            "p95_ms_range": [min(p95), max(p95)],
            "p50_ms_per_run": [r["k6"]["p50_ms"] for r in final["runs"]],
            "p99_ms_per_run": [r["k6"]["p99_ms"] for r in final["runs"]],
            "throughput_per_run": [r["k6"]["achieved_rate"] for r in final["runs"]],
        },
        "valid": all(r["valid"] for r in final["runs"]),
    }
    (EVIDENCE / "baseline.json").write_text(json.dumps(manifest, indent=2) + "\n")
    log(f"done: R={manifest['R']} valid={manifest['valid']} p95 per run={p95}")
    if not args.keep_stack:
        run(COMPOSE + ["down", "-v"], capture_output=True)


if __name__ == "__main__":
    main()
