#!/usr/bin/env python3
"""Phase 6 reproduction (PROJECT_PLAN 11 Phase 6, 14.4 "새 환경에서 근거가 연결된 재현 명령으로 기존 완료 조건을 확인").

Runs from the working tree and reproduces the committed code (git HEAD) in a fresh environment:
  1. fresh clone   `git clone --no-local` of HEAD into a new temporary directory outside the repository, an empty
                   GRADLE_USER_HOME (Gradle distribution and every dependency downloaded again and checked against
                   gradle/verification-metadata.xml), no build output, and no containers or volumes of the
                   compose project before the start.
  2. regressions   every required gate script of the commit (unit, integration, critical, phase0-fixtures,
                   phase1..phase5) inside the clone; JUnit XML copied and counted (zero tests, failures, errors or
                   skips fail the step).
  3. performance   representative scenarios of Phase 5 (normal = Normal Load Test, recheck = Recovery Test) with the
                   commit's own perf/performance.py (target combination, R = 110 req/s, 60s warm-up, 180s, validity
                   rules unchanged), compared with docs/experiments/phase5/results.json.
  4. API + faults  Compose stack of the commit, recreated app (target combination): the public API contract
                   (API_SPEC.md), supplier 503 -> partial detail and PRICE_CHECK_UNAVAILABLE with the circuit OPEN
                   and short-circuited calls, recovery to CLOSED after the fault clears, supplier latency cut by the
                   deadline, DB down -> STAY_DATA_UNAVAILABLE without any supplier call and recovery, Prometheus and
                   Grafana answering.
  5. cleanup       `docker compose down -v`; no container or volume of the project remains.

The record (docs/experiments/phase6/reproduction.json) keeps the SHA-256 of every code input of the commit so the
phase6-reproduction gate can tell whether the current tree is still the reproduced one.

Usage: python3 perf/reproduction.py [--keep-clone] [--skip-gates] [--skip-perf]   (skips are diagnostic only)
"""
import argparse
import datetime as dt
import getpass
import hashlib
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / "docs" / "experiments" / "phase6"
PHASE5 = ROOT / "docs" / "experiments" / "phase5" / "results.json"
APP = "http://localhost:18080"
WIREMOCK = "http://localhost:18089/__admin"
PROMETHEUS = "http://localhost:19090"
GRAFANA = "http://localhost:13000"
PROJECT = "triprush-perf"
GATES = ("unit", "integration", "critical", "phase0-fixtures", "phase1-baseline", "phase2-resilience", "phase3-cache",
         "phase4-concurrency", "phase5-performance")
CODE_INPUTS = ("src", "perf", "scripts/verification", "spikes", "gradle", "gradlew", "build.gradle", "settings.gradle",
               "gradle.lockfile")
# Added by Phase 6 itself: they read or produce the evidence and are not part of the reproduced commit.
PHASE6_FILES = {"perf/reproduction.py", "scripts/verification/phase6-reproduction",
                "src/test/java/com/triprush/evidence/Phase6ReproductionEvidenceTest.java"}
PERF_SCENARIOS = ("normal", "recheck")
# perf/performance.py TARGET_ENV (6.1 target combination) for the app recreated before the API and fault checks.
TARGET_ENV = {"TRIPRUSH_PERF_PROFILE": "cg4", "TRIPRUSH_PERF_CACHE_ENABLED": "true",
              "TRIPRUSH_PERF_DETAIL_OVERALL": "1000ms", "TRIPRUSH_PERF_PRICE_CHECK_OVERALL": "850ms",
              "TRIPRUSH_PERF_SUPPLIER_STAGE": "550ms", "TRIPRUSH_PERF_REVIEW_DELAY": "0ms"}
QUERY = "checkIn=2027-01-15&checkOut=2027-01-17&guests=2"
SUPPLIER_ANY = "/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/(offers|price-check)"
OFFERS_ANY = "/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/offers"
DETAIL_DEADLINE_MS = 1000
LATENCY_SLACK_MS = 150
RECOVERY_LIMIT_S = 45
DB_RECOVERY_LIMIT_S = 90
STATE = {0.0: "CLOSED", 1.0: "OPEN", 2.0: "HALF_OPEN"}


def log(message):
    print(f"[{dt.datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


def out(argv, cwd=ROOT, env=None):
    return subprocess.run(argv, cwd=cwd, env=env, capture_output=True, text=True).stdout.strip()


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


# Local paths and the account name are masked in copied evidence before it is hashed (as in Phase 0's JUnit XML).
MASKS = []


def set_masks(work):
    home = str(Path.home())
    MASKS[:] = [(str(work.resolve()), "$WORK"), (str(work), "$WORK"), (home, "$HOME"),
                (f"by {getpass.getuser()}", "by $USER")]


def mask(text):
    """Masks local paths and the account name, and drops line-end whitespace and trailing blank lines (git diff
    --check) before the evidence is hashed; every caller writes a whole evidence file."""
    for raw, replacement in MASKS:
        text = text.replace(raw, replacement)
    return "\n".join(line.rstrip() for line in text.splitlines()).rstrip("\n") + "\n"


def mask_file(path):
    path = Path(path)
    path.write_text(mask(path.read_text(encoding="utf-8")), encoding="utf-8")


def java21():
    home = os.environ.get("TRIPRUSH_JAVA21_HOME") or out(["/usr/libexec/java_home", "-v", "21"])
    if not home or not (Path(home) / "bin" / "java").exists():
        raise SystemExit("JDK 21 not found (set TRIPRUSH_JAVA21_HOME)")
    return home


# ---------------------------------------------------------------------------------------------------- fresh clone

def check_tree(commit):
    """The working tree's code inputs must equal the commit; otherwise the clone would test other code."""
    dirty = out(["git", "status", "--porcelain", "--untracked-files=all", "--", *CODE_INPUTS]).splitlines()
    changed = sorted({line[3:] for line in dirty} - PHASE6_FILES)
    if changed:
        raise SystemExit(f"code inputs differ from {commit[:12]} (commit them first): {changed[:10]}")


def code_inputs(clone):
    """The reproduced code: tracked code inputs minus PHASE6_FILES, the same set the evidence test rebuilds from the
    current tree. The runner itself is pinned separately by runner.sha256."""
    names = out(["git", "ls-files", "-z", "--", *CODE_INPUTS], cwd=clone).split("\0")
    return {name: sha256(clone / name) for name in sorted(n for n in names if n and n not in PHASE6_FILES)}


def project_resources():
    label = f"label=com.docker.compose.project={PROJECT}"
    return {"containers": out(["docker", "ps", "-a", "-q", "--filter", label]).split(),
            "volumes": out(["docker", "volume", "ls", "-q", "--filter", label]).split(),
            "networks": out(["docker", "network", "ls", "-q", "--filter", label]).split()}


def fresh_clone(work, commit):
    clone = work / "triprush"
    subprocess.run(["git", "clone", "--quiet", "--no-local", "--no-hardlinks", str(ROOT), str(clone)], check=True)
    subprocess.run(["git", "checkout", "--quiet", "--detach", commit], cwd=clone, check=True)
    gradle_home = work / "gradle-home"
    gradle_home.mkdir()
    return clone, gradle_home, {
        "clone_dir_outside_repo": not str(clone.resolve()).startswith(str(ROOT)),
        "clone_head": out(["git", "rev-parse", "HEAD"], cwd=clone),
        "clone_status_clean": out(["git", "status", "--porcelain"], cwd=clone) == "",
        "build_dir_absent": not (clone / "build").exists() and not (clone / "spikes" / "phase0" / "build").exists(),
        "gradle_user_home_empty": not any(gradle_home.iterdir()),
    }


# ---------------------------------------------------------------------------------------------------- gates

def junit_counts(directory):
    counts = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    files = {}
    for xml in sorted(directory.glob("TEST-*.xml")):
        suite = ET.parse(xml).getroot()
        for key in counts:
            counts[key] += int(suite.get(key, 0))
        files[xml.name] = sha256(xml)
    return counts, files


def run_gate(clone, env, gate):
    junit = EVIDENCE / "junit" / gate
    shutil.rmtree(junit, ignore_errors=True)
    junit.mkdir(parents=True)
    started = time.time()
    result = subprocess.run([str(clone / "scripts" / "verification" / gate)], cwd=clone,
                            env=dict(env, TRIPRUSH_JUNIT_DIR=str(junit)), capture_output=True, text=True)
    seconds = round(time.time() - started, 1)
    log_tail = (result.stdout + result.stderr).splitlines()[-80:]
    (EVIDENCE / "logs" / f"{gate}.log").write_text(mask("\n".join(log_tail) + "\n"))
    for xml in junit.glob("TEST-*.xml"):
        mask_file(xml)
    counts, files = junit_counts(junit)
    passed = (result.returncode == 0 and counts["tests"] > 0
              and counts["failures"] == counts["errors"] == counts["skipped"] == 0)
    log(f"gate {gate}: exit {result.returncode}, {counts} in {seconds}s -> {'PASS' if passed else 'FAIL'}")
    return {"argv": [f"scripts/verification/{gate}"], "exit": result.returncode, "seconds": seconds, **counts,
            "junit_dir": f"junit/{gate}", "junit_files": files, "log": f"logs/{gate}.log", "pass": passed}


# ---------------------------------------------------------------------------------------------------- performance

def run_performance(clone, env):
    argv = ["python3", "perf/performance.py", "--only", ",".join(PERF_SCENARIOS), "--reps", "1", "--keep-stack"]
    source = clone / "docs" / "experiments" / "phase5"
    # The clone carries the committed Phase 5 runs (r1-r3 of every scenario); performance.py summarizes every run
    # file it finds, so the clone's copies are removed (after the gates checked them) to summarize only this run.
    shutil.rmtree(source / "runs")
    (source / "results.json").unlink()
    started = time.time()
    result = subprocess.run([sys.executable] + argv[1:], cwd=clone, env=env, capture_output=True, text=True)
    (EVIDENCE / "logs" / "performance.log").write_text(mask(result.stdout + result.stderr[-4000:]))
    if result.returncode != 0:
        raise SystemExit(f"perf/performance.py failed ({result.returncode}); see {EVIDENCE / 'logs' / 'performance.log'}")
    target = EVIDENCE / "performance"
    shutil.rmtree(target, ignore_errors=True)
    (target / "runs").mkdir(parents=True)
    for name in ("results.json", "environment.json", "seed-manifest.json", "dashboard-check.json"):
        shutil.copyfile(source / name, target / name)
    for scenario in PERF_SCENARIOS:
        for suffix in ("", "-summary", "-prometheus", "-samples"):
            name = f"{scenario}-r1{suffix}.json"
            shutil.copyfile(source / "runs" / name, target / "runs" / name)
    # environment.json and the k6 stderr tail in run records can carry clone paths. Run records keep the SHA-256 of
    # the summary and Prometheus files, which hold no paths and are copied unchanged.
    for path in [target / "environment.json", *(target / "runs" / f"{s}-r1.json" for s in PERF_SCENARIOS)]:
        mask_file(path)
    reproduced = json.loads((target / "results.json").read_text())
    return {"argv": argv, "seconds": round(time.time() - started, 1), "dir": "performance",
            "files": {str(p.relative_to(target)): sha256(p) for p in sorted(target.rglob("*.json"))},
            "comparison": compare(reproduced, json.loads(PHASE5.read_text()))}


def compare(new, old):
    """Same verdicts as Phase 5 are required; the size of a latency difference is explained with the environment."""
    cells = {}
    for scenario in PERF_SCENARIOS:
        n, o = new["cells"][scenario], old["cells"][scenario]
        ns, os_ = n["stages"]["measure"], o["stages"]["measure"]
        p95_new, p95_old = ns["p95_ms"][0], os_["p95_ms_median_valid"]
        cell = {"valid": n["valid_runs"] == 1, "reasons": n["reasons"][0],
                "p50_ms": {"phase6": ns["p50_ms"][0], "phase5_runs": os_["p50_ms"]},
                "p95_ms": {"phase6": p95_new, "phase5_median": p95_old, "phase5_runs": os_["p95_ms"],
                           "delta_pct": round((p95_new - p95_old) / p95_old * 100, 1)},
                "p99_ms": {"phase6": ns["p99_ms"][0], "phase5_runs": os_["p99_ms"]},
                "achieved_rate": {"phase6": ns["achieved_rate"][0], "phase5_runs": os_["achieved_rate"]},
                "dropped": {"phase6": ns["dropped"][0], "phase5_runs": os_["dropped"]},
                "ratios": {"phase6": ns["ratios"][0], "phase5_runs": os_["ratios"]},
                "attempts": {"phase6": n["attempts"][0], "phase5_runs": o["attempts"]},
                "rejections": {"phase6": n["rejections"][0], "phase5_runs": o["rejections"]}}
        if scenario == "recheck":
            cell["recovery"] = {"phase6": n["recovery"][0], "phase5_runs": o["recovery"]}
            rec = n["recovery"][0]["recheck"]
            cell["recovery_reproduced"] = (rec["closed_after_clear_s"] is not None
                                           and rec["open_after_refault_s"] is not None)
        cells[scenario] = cell
    verdicts = {}
    for name, h in new["hypotheses"].items():
        if h.get("scenario") not in PERF_SCENARIOS:
            continue
        verdicts[name] = {"phase6": h["verdict"], "phase6_values": h["values_valid_runs"],
                          "phase5": old["hypotheses"][name]["verdict"], "limit": h["limit"], "op": h["op"],
                          "same": h["verdict"] == old["hypotheses"][name]["verdict"]}
    reproduced = (all(c["valid"] for c in cells.values()) and bool(verdicts)
                  and all(v["same"] for v in verdicts.values()) and cells["recheck"]["recovery_reproduced"])
    return {"cells": cells, "hypotheses": verdicts, "reproduced": reproduced}


# ---------------------------------------------------------------------------------------------------- API + faults

def call(method, path, body=None, timeout=6):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(APP + path, data=data, method=method, headers={"Content-Type": "application/json"})
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, text = response.status, response.read().decode()
    except urllib.error.HTTPError as error:
        status, text = error.code, error.read().decode()
    elapsed = round((time.perf_counter() - started) * 1000, 1)
    try:
        parsed = json.loads(text) if text else None
    except json.JSONDecodeError:
        parsed = {"raw": text[:200]}
    return status, parsed, elapsed


def wiremock(method, path, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    request = urllib.request.Request(WIREMOCK + path, data=data, method=method,
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=5) as response:
        text = response.read().decode()
        return json.loads(text) if text else {}


def metric(lines, name, **labels):
    total = 0.0
    for line in lines:
        key, _, value = line.rpartition(" ")
        if key.split("{", 1)[0] == name and all(f'{k}="{v}"' in key for k, v in labels.items()):
            total += float(value)
    return total


def snapshot():
    with urllib.request.urlopen(APP + "/actuator/prometheus", timeout=5) as response:
        lines = [line for line in response.read().decode().splitlines() if line and not line.startswith("#")]
    return {"attempts": metric(lines, "triprush_supplier_http_attempts_total"),
            "attempts_offers": metric(lines, "triprush_supplier_http_attempts_total", operation="offers"),
            "attempts_recheck": metric(lines, "triprush_supplier_http_attempts_total", operation="recheck"),
            "circuit_open_offers": metric(lines, "triprush_supplier_resilience_rejections_total", operation="offers",
                                          reason="circuit_open"),
            "circuit_open_recheck": metric(lines, "triprush_supplier_resilience_rejections_total",
                                           operation="recheck", reason="circuit_open"),
            "circuit_offers": metric(lines, "triprush_supplier_circuit_state", operation="offers"),
            "circuit_recheck": metric(lines, "triprush_supplier_circuit_state", operation="recheck")}


def diff(before, after):
    return {k: round(after[k] - before[k], 3) for k in before if not k.startswith("circuit_offers")
            and not k.startswith("circuit_recheck")}


def recheck_body(amount="240000", room="room-1"):
    body = {"roomId": room, "rateId": "rate-1", "checkIn": "2027-01-15", "checkOut": "2027-01-17", "guests": 2,
            "displayedPrice": {"amount": amount, "currency": "KRW", "basis": "TOTAL_INCL_TAX_FEES"}}
    if room is None:
        body.pop("roomId")
    return body


def check(results, name, passed, **detail):
    results.append({"name": name, "pass": bool(passed), **detail})
    log(f"check {name}: {'PASS' if passed else 'FAIL'} {json.dumps(detail, ensure_ascii=False)[:300]}")


def compose(clone, *args, env=None):
    return subprocess.run(["docker", "compose", "-f", str(clone / "perf" / "compose.yaml"), *args], cwd=clone,
                          env=env, capture_output=True, text=True, check=True)


def wait_health(limit=180):
    deadline = time.time() + limit
    while time.time() < deadline:
        try:
            status, body, _ = call("GET", "/actuator/health", timeout=3)
            if status == 200 and body and body.get("status") == "UP":
                return
        except OSError:
            pass
        time.sleep(1)
    raise SystemExit("app did not become healthy")


def warm_up():
    """A cold JVM can exceed the 200ms stay budget on its first requests (same as baseline.prepare)."""
    streak = 0
    for attempt in range(60):
        try:
            status, body, _ = call("GET", f"/stays/{1000 + attempt}/detail?{QUERY}")
            ok = status == 200 and body["offers"]["status"] == "AVAILABLE" and not body["partial"]
        except (OSError, KeyError, TypeError):
            ok = False
        streak = streak + 1 if ok else 0
        if streak >= 5:
            return attempt + 1
        time.sleep(0.2)
    raise SystemExit("app did not warm up")


def api_checks(results):
    stay = 1
    before = snapshot()
    status, body, ms = call("GET", f"/stays/{stay}/detail?{QUERY}")
    body = body or {}
    items = body.get("offers", {}).get("items", [])
    check(results, "detail_available", status == 200 and body["stay"]["id"] == stay
          and body["offers"]["status"] == "AVAILABLE" and bool(items)
          and all(isinstance(i["price"]["amount"], str) for i in items) and body["partial"] is False
          and body["reviews"]["status"] in ("AVAILABLE", "EMPTY"),
          request=f"GET /stays/{stay}/detail?{QUERY}", status=status, ms=ms, offers=body.get("offers"),
          reviews=body.get("reviews"), partial=body.get("partial"), supplier=diff(before, snapshot()))

    for name, path, field, code in (
            ("detail_invalid_guests", f"/stays/{stay}/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=9",
             "guests", "OUT_OF_RANGE"),
            ("detail_invalid_dates", f"/stays/{stay}/detail?checkIn=2027-01-17&checkOut=2027-01-15&guests=2",
             "checkOut", "MUST_BE_AFTER_CHECK_IN")):
        before = snapshot()
        status, body, ms = call("GET", path)
        body = body or {}
        supplier = diff(before, snapshot())
        check(results, name, status == 400 and body.get("code") == "INVALID_REQUEST"
              and {"field": field, "code": code} in body.get("violations", []) and supplier["attempts"] == 0,
              request=f"GET {path}", status=status, ms=ms, body=body, supplier=supplier)

    before = snapshot()
    status, body, ms = call("GET", f"/stays/999999/detail?{QUERY}")
    supplier = diff(before, snapshot())
    check(results, "detail_stay_not_found", status == 404 and body == {"code": "STAY_NOT_FOUND"}
          and supplier["attempts"] == 0, request=f"GET /stays/999999/detail?{QUERY}", status=status, ms=ms,
          body=body, supplier=supplier)

    for name, amount, expect in (("price_check_confirmed", "240000", "CONFIRMED"),
                                 ("price_check_price_changed", "230000", "PRICE_CHANGED")):
        before = snapshot()
        status, body, ms = call("POST", f"/stays/{stay}/price-check", recheck_body(amount))
        body = body or {}
        supplier = diff(before, snapshot())
        ok = (status == 200 and body.get("status") == expect and str(body.get("checkedAt", "")).endswith("Z")
              # The supplier's amount string is passed through unchanged (API_SPEC: price.amount stays a string).
              and body.get("currentPrice") == {"amount": "240000.00", "currency": "KRW",
                                               "basis": "TOTAL_INCL_TAX_FEES"}
              and supplier["attempts_recheck"] == 1)
        if expect == "PRICE_CHANGED":
            ok = ok and body.get("direction") == "INCREASED"
        check(results, name, ok, request=f"POST /stays/{stay}/price-check displayedPrice={amount} KRW", status=status,
              ms=ms, body=body, supplier=supplier)

    before = snapshot()
    status, body, ms = call("POST", f"/stays/{stay}/price-check", recheck_body(room=None))
    body = body or {}
    supplier = diff(before, snapshot())
    check(results, "price_check_invalid_request", status == 400 and body.get("code") == "INVALID_REQUEST"
          and {"field": "roomId", "code": "REQUIRED"} in body.get("violations", []) and supplier["attempts"] == 0,
          request=f"POST /stays/{stay}/price-check without roomId", status=status, ms=ms, body=body, supplier=supplier)


def dedupe(timeline):
    out_list, last = [], None
    for point in timeline:
        key = (point["offers"], point["recheck"])
        if key != last:
            out_list.append(point)
            last = key
    return out_list


def wait_recovered(start_stay, limit=RECOVERY_LIMIT_S):
    """Fault cleared: poll detail and re-check until both answer normally and both circuits are CLOSED."""
    cleared = time.time()
    timeline, stay = [], start_stay
    detail_ok = recheck_ok = False
    while time.time() - cleared < limit:
        s = snapshot()
        timeline.append({"t_s": round(time.time() - cleared, 1), "offers": STATE.get(s["circuit_offers"]),
                         "recheck": STATE.get(s["circuit_recheck"])})
        if not detail_ok:
            status, body, _ = call("GET", f"/stays/{stay}/detail?{QUERY}")
            stay += 1
            detail_ok = status == 200 and body["offers"]["status"] == "AVAILABLE"
        if not recheck_ok:
            status, body, _ = call("POST", "/stays/1/price-check", recheck_body())
            recheck_ok = status == 200 and body.get("status") == "CONFIRMED"
        if detail_ok and recheck_ok:
            after = snapshot()
            timeline.append({"t_s": round(time.time() - cleared, 1), "offers": STATE.get(after["circuit_offers"]),
                             "recheck": STATE.get(after["circuit_recheck"])})
            if after["circuit_offers"] == 0 and after["circuit_recheck"] == 0:
                return {"recovered": True, "seconds": round(time.time() - cleared, 1), "timeline": dedupe(timeline)}
            detail_ok = recheck_ok = False
        time.sleep(1)
    return {"recovered": False, "seconds": None, "timeline": dedupe(timeline)}


def fault_checks(results, clone):
    # F1 supplier 503 on every supplier path: detail degrades to a partial answer, the offers circuit opens and
    # later calls are short-circuited (no physical attempt).
    wiremock("POST", "/mappings", {"priority": 1, "request": {"method": "ANY", "urlPathPattern": SUPPLIER_ANY},
                                   "response": {"status": 503}, "metadata": {"triprush-fault": "phase6-fail503"}})
    before = snapshot()
    answers = [call("GET", f"/stays/{stay}/detail?{QUERY}") for stay in range(101, 131)]
    after = snapshot()
    supplier = diff(before, after)
    partial = all(st == 200 and b["offers"]["status"] == "UNKNOWN" and b["offers"]["items"] == []
                  and b["partial"] is True and b["stay"]["id"] for st, b, _ in answers)
    check(results, "fault_supplier_503_detail_partial", partial and after["circuit_offers"] == 1
          and supplier["circuit_open_offers"] > 0 and supplier["attempts_offers"] < len(answers),
          requests=len(answers), statuses=sorted({st for st, _, _ in answers}),
          offers_states=sorted({b["offers"]["status"] for _, b, _ in answers if b and "offers" in b}),
          max_ms=max(ms for _, _, ms in answers), circuit_offers_after=STATE.get(after["circuit_offers"]),
          supplier=supplier, sample=answers[-1][1])

    before = snapshot()
    answers = [call("POST", "/stays/1/price-check", recheck_body()) for _ in range(20)]
    after = snapshot()
    supplier = diff(before, after)
    check(results, "fault_supplier_503_price_check_unavailable",
          all(st == 503 and b == {"status": "UNAVAILABLE", "code": "PRICE_CHECK_UNAVAILABLE"} for st, b, _ in answers)
          and after["circuit_recheck"] == 1 and supplier["circuit_open_recheck"] > 0
          and supplier["attempts_recheck"] < len(answers),
          requests=len(answers), statuses=sorted({st for st, _, _ in answers}),
          circuit_recheck_after=STATE.get(after["circuit_recheck"]), supplier=supplier, sample=answers[-1][1])

    wiremock("POST", "/mappings/reset")
    recovered = wait_recovered(201)
    check(results, "fault_supplier_recovery_closed", recovered["recovered"], limit_s=RECOVERY_LIMIT_S,
          wait_duration_in_open_state_s=10, **recovered)

    # F2 supplier latency (offers answer after 2s): the deadline cuts the stage, the detail still answers in time.
    base = json.loads((clone / "perf" / "wiremock" / "mappings" / "offers-l050.json").read_text())
    wiremock("POST", "/mappings", {"priority": 1, "request": dict(base["request"], urlPathPattern=OFFERS_ANY),
                                   "response": dict(base["response"], fixedDelayMilliseconds=2000),
                                   "metadata": {"triprush-fault": "phase6-latency"}})
    answers = [call("GET", f"/stays/{stay}/detail?{QUERY}") for stay in range(301, 309)]
    check(results, "fault_supplier_latency_deadline",
          all(st == 200 and b["offers"]["status"] == "UNKNOWN" and b["partial"] is True for st, b, _ in answers)
          and max(ms for _, _, ms in answers) <= DETAIL_DEADLINE_MS + LATENCY_SLACK_MS,
          requests=len(answers), supplier_delay_ms=2000, detail_deadline_ms=DETAIL_DEADLINE_MS,
          max_ms=max(ms for _, _, ms in answers), ms=[ms for _, _, ms in answers], sample=answers[-1][1])
    wiremock("POST", "/mappings/reset")
    recovered = wait_recovered(401)
    check(results, "fault_latency_recovery_closed", recovered["recovered"], limit_s=RECOVERY_LIMIT_S, **recovered)

    # F3 DB down: the required stay lookup fails -> 503 STAY_DATA_UNAVAILABLE on both APIs, no supplier call.
    compose(clone, "stop", "mysql")
    try:
        before = snapshot()
        detail = call("GET", f"/stays/5001/detail?{QUERY}")
        recheck = call("POST", "/stays/5002/price-check", recheck_body())
        supplier = diff(before, snapshot())
        expected = {"code": "STAY_DATA_UNAVAILABLE"}
        check(results, "fault_db_down_stay_data_unavailable",
              detail[0] == 503 and detail[1] == expected and recheck[0] == 503 and recheck[1] == expected
              and supplier["attempts"] == 0,
              detail={"status": detail[0], "body": detail[1], "ms": detail[2]},
              price_check={"status": recheck[0], "body": recheck[1], "ms": recheck[2]}, supplier=supplier)
    finally:
        compose(clone, "start", "mysql")
    started = time.time()
    seconds = None
    while time.time() - started < DB_RECOVERY_LIMIT_S:
        try:
            status, body, _ = call("GET", f"/stays/5003/detail?{QUERY}")
            if status == 200 and body["offers"]["status"] == "AVAILABLE":
                seconds = round(time.time() - started, 1)
                break
        except OSError:
            pass
        time.sleep(1)
    check(results, "fault_db_recovery", seconds is not None, seconds_after_start=seconds, limit_s=DB_RECOVERY_LIMIT_S)


def observability_checks(results):
    with urllib.request.urlopen(PROMETHEUS + "/api/v1/query?" + urllib.parse.urlencode({"query": "up"}),
                                timeout=5) as response:
        up = json.loads(response.read().decode())["data"]["result"]
    check(results, "prometheus_scrapes_app", any(r["value"][1] == "1" for r in up),
          targets=[{"job": r["metric"].get("job"), "up": r["value"][1]} for r in up])
    with urllib.request.urlopen(GRAFANA + "/api/dashboards/uid/triprush-phase5", timeout=5) as response:
        dashboard = json.loads(response.read().decode())["dashboard"]
    check(results, "grafana_dashboard_provisioned", bool(dashboard.get("panels")), title=dashboard.get("title"),
          panels=len(dashboard.get("panels", [])))


def live_checks(clone, env):
    log("recreate app with the target combination (empty cache, circuits CLOSED)")
    compose(clone, "up", "-d", "--force-recreate", "--no-deps", "app", env=dict(env, **TARGET_ENV))
    wait_health()
    warm = warm_up()
    wiremock("POST", "/mappings/reset")
    results = []
    api_checks(results)
    fault_checks(results, clone)
    observability_checks(results)
    containers = {}
    for service in ("app", "mysql", "wiremock", "prometheus", "grafana"):
        container = compose(clone, "ps", "-q", service).stdout.strip()
        containers[service] = {"image": out(["docker", "inspect", "--format", "{{.Config.Image}}", container]),
                               "image_id": out(["docker", "inspect", "--format", "{{.Image}}", container])}
    return {"warm_up_requests": warm, "app_env": TARGET_ENV, "containers": containers, "checks": results}


# ---------------------------------------------------------------------------------------------------- environment

def environment(java_home, gradle_home):
    pmset = out(["pmset", "-g", "batt"])
    return {
        "recorded_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
        "host": {"os": f"{platform.system()} {platform.release()}", "machine": platform.machine(),
                 "cpu_count": os.cpu_count(), "memory_bytes": int(out(["sysctl", "-n", "hw.memsize"]) or 0),
                 "power": "AC" if "AC Power" in pmset else "battery"},
        "docker": out(["docker", "info", "--format", "{{.ServerVersion}} cpus={{.NCPU}} mem={{.MemTotal}}"]),
        "compose": out(["docker", "compose", "version", "--short"]),
        "java": subprocess.run([f"{java_home}/bin/java", "-version"], capture_output=True, text=True)
        .stderr.splitlines()[0],
        "k6": out(["k6", "version"]).splitlines()[0],
        "python": platform.python_version(),
        "git": out(["git", "--version"]),
        "gradle_user_home_downloaded_bytes": sum(p.stat().st_size for p in gradle_home.rglob("*") if p.is_file()),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--keep-clone", action="store_true")
    parser.add_argument("--skip-gates", action="store_true", help="diagnostic only; the record is then not evidence")
    parser.add_argument("--skip-perf", action="store_true", help="diagnostic only; the record is then not evidence")
    args = parser.parse_args()
    commit = out(["git", "rev-parse", "HEAD"])
    check_tree(commit)
    java_home = java21()
    diagnostic = args.skip_gates or args.skip_perf
    if diagnostic:
        # A partial run never touches the recorded evidence: logs, JUnit XML and performance files go to build/.
        global EVIDENCE
        EVIDENCE = ROOT / "build" / "phase6-diagnostic"
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    (EVIDENCE / "logs").mkdir(exist_ok=True)
    before = project_resources()
    if any(before.values()):
        raise SystemExit(f"compose project {PROJECT} still has resources {before}; run "
                         f"`docker compose -f perf/compose.yaml down -v` first")
    work = Path(tempfile.mkdtemp(prefix="triprush-phase6-"))
    set_masks(work)
    started = time.time()
    record = {"experiment": "phase6-reproduction", "commit": commit,
              "commit_subject": out(["git", "log", "-1", "--format=%s", commit]),
              "started_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
              "runner": {"file": "perf/reproduction.py", "sha256": sha256(ROOT / "perf" / "reproduction.py")},
              "diagnostic": diagnostic, "gates": {}, "performance": None, "live": {"checks": []}}
    try:
        log(f"fresh clone of {commit[:12]} into {work}")
        clone, gradle_home, fresh = fresh_clone(work, commit)
        record["fresh_environment"] = dict(fresh, compose_project=PROJECT, compose_resources_before=before)
        record["code_inputs"] = code_inputs(clone)
        env = dict(os.environ, GRADLE_USER_HOME=str(gradle_home), TRIPRUSH_JAVA21_HOME=java_home)
        env.pop("TRIPRUSH_JUNIT_DIR", None)
        if not args.skip_gates:
            record["gates"] = {gate: run_gate(clone, env, gate) for gate in GATES}
        if args.skip_perf:
            log("skip performance; start the stack only")
            subprocess.run([sys.executable, "-c", "import sys; sys.path.insert(0, 'perf'); import baseline; "
                            "baseline.prepare()"], cwd=clone, env=env, check=True)
        else:
            log(f"performance: {PERF_SCENARIOS} x1 with the commit's perf/performance.py")
            record["performance"] = run_performance(clone, env)
        record["live"] = live_checks(clone, env)
        record["environment"] = environment(java_home, gradle_home)
    finally:
        clone_compose = work / "triprush" / "perf" / "compose.yaml"
        if clone_compose.exists():
            subprocess.run(["docker", "compose", "-f", str(clone_compose), "down", "-v", "--remove-orphans"],
                           capture_output=True)
        record["cleanup"] = {"compose_down_v": True, "resources_after": project_resources()}
        record["seconds"] = round(time.time() - started, 1)
        if not args.keep_clone:
            shutil.rmtree(work, ignore_errors=True)
        record["cleanup"]["clone_removed"] = not work.exists()
        checks = record["live"]["checks"]
        record["summary"] = {
            "gates_pass": bool(record["gates"]) and all(g["pass"] for g in record["gates"].values()),
            "tests_total": sum(g["tests"] for g in record["gates"].values()),
            "performance_reproduced": bool(record["performance"])
            and record["performance"]["comparison"]["reproduced"],
            "live_checks_pass": bool(checks) and all(c["pass"] for c in checks), "live_checks": len(checks),
            "cleanup_clean": not any(record["cleanup"]["resources_after"].values()),
        }
        record["pass"] = not diagnostic and all(v for k, v in record["summary"].items()
                                                if k not in ("tests_total", "live_checks"))
        target = EVIDENCE / ("diagnostic.json" if diagnostic else "reproduction.json")
        target.write_text(json.dumps(record, indent=2, ensure_ascii=False) + "\n")
        log(f"done in {record['seconds']}s: {record['summary']} -> {target}")
    sys.exit(0 if record["pass"] or diagnostic else 1)


if __name__ == "__main__":
    main()
