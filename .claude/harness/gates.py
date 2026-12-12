"""Run named checks and retain structured results without raw command output."""
import json
import os
import re
import shutil
import selectors
import signal
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import policy
from policy import BASE, digest

MAX_REPORT_BYTES = 2 * 1024 * 1024


def run(root, argv, timeout, extra_env=None):
    start = time.monotonic()
    try:
        process = subprocess.Popen(
            argv, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            stdin=subprocess.DEVNULL, start_new_session=True,
            env={**os.environ, **(extra_env or {})},
        )
    except OSError:
        return {"status": "UNAVAILABLE", "exit": None, "ms": 0, "argv": argv}, b""
    timed_out = False
    tail = bytearray()
    with process.stdout, selectors.DefaultSelector() as reader:
        reader.register(process.stdout, selectors.EVENT_READ)
        try:
            remaining = start + timeout - time.monotonic()
            while remaining > 0 and reader.select(remaining):
                chunk = os.read(process.stdout.fileno(), 65536)
                if not chunk:
                    break
                tail.extend(chunk)
                del tail[:-65536]
                remaining = start + timeout - time.monotonic()
            code = process.wait(timeout=max(0, start + timeout - time.monotonic()))
        except subprocess.TimeoutExpired:
            timed_out = True
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            code = process.wait()
    return {
        "status": "TIMEOUT" if timed_out else "PASS" if code == 0 else "FAIL",
        "exit": code, "ms": round((time.monotonic() - start) * 1000),
        "argv": argv, "output_fingerprint": digest(tail.hex()),
    }, tail


def junit_summary(directory):
    counts = dict(tests=0, failed=0, skipped=0)
    files = sorted(directory.glob("*.xml"))
    if not files or len(files) > 100:
        raise ValueError("JUnit 보고서 누락 또는 제한 초과")
    for report in files:
        if report.is_symlink() or report.stat().st_size > MAX_REPORT_BYTES:
            raise ValueError("JUnit 보고서 제한 초과")
        raw = report.read_bytes()
        if b"<!DOCTYPE" in raw.upper() or b"<!ENTITY" in raw.upper():
            raise ValueError("JUnit DTD 또는 entity")
        parsed = ET.fromstring(raw)
        if parsed.tag not in {"testsuite", "testsuites"}:
            raise ValueError("JUnit 루트 오류")
        for suite in parsed.iter("testsuite"):
            for attribute, target in (("failures", "failed"), ("errors", "failed"), ("skipped", "skipped")):
                if int(suite.get(attribute, "0")) > 0:
                    counts[target] = max(1, counts[target])
        for case in parsed.iter("testcase"):
            counts["tests"] += 1
            counts["failed"] += int(case.find("failure") is not None or case.find("error") is not None)
            counts["skipped"] += int(case.find("skipped") is not None)
        if any(suite.find("error") is not None for suite in parsed.iter("testsuite")):
            counts["failed"] += 1
    return counts


def execute(root, config, gate, paths=()):
    if gate == "diff":
        runs = []
        git_diff = ["git", "--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv", "--check"]
        path_args = ["--", *paths] if paths else []
        for options in ([], ["--cached"]):
            result, _ = run(root, [*git_diff, *options, *path_args], 5)
            runs.append(result)
        if paths:
            listing = subprocess.run(["git", "ls-files", "--cached", "-z"], cwd=root,
                                     capture_output=True, check=True, timeout=3)
            tracked = {os.fsdecode(item) for item in listing.stdout.split(b"\0")}
            for path in paths:
                if path in tracked or not (root / path).is_file():
                    continue
                result, _ = run(root, [*git_diff, "--no-index", "--", os.devnull, path], 5)
                # No-index sets the difference bit even when the whitespace check passes.
                if result["exit"] == 1 and result["status"] == "FAIL":
                    result["status"] = "PASS"
                runs.append(result)
        return {"status": next((r["status"] for r in runs if r["status"] != "PASS"), "PASS"), "runs": runs}
    if gate == "harness":
        argv = [sys.executable, "-m", "unittest", "discover", "-s", "tests/harness", "-b"]
        result, tail = run(root, argv, 60)
        count = re.search(rb"(?m)^Ran (\d+) tests? in ", tail)
        skip = re.search(rb"\bskipped=(\d+)", tail)
        result["tests"] = int(count[1]) if count else 0
        result["skipped"] = int(skip[1]) if skip else 0
        if result["status"] == "PASS" and (not result["tests"] or result["skipped"]):
            result["status"] = "INCOMPLETE"
        return result
    if gate == "harness-runtime":
        return harness_runtime(root, config)
    if gate == "phase0-design":
        return phase0_design(root, config)
    # The registry can enable only the fixed script for each named gate.
    if gate not in config["application_gates"] or not re.fullmatch(r"[a-z0-9-]{1,40}", gate):
        return {"status": "UNCONFIGURED", "reason": "not_registered",
                "next_actions": [f"scripts/verification/{gate} 작성 후 phases.json application_gates 등록(사용자 승인)"]}
    script = root / "scripts/verification" / gate
    if not script.is_file() or script.resolve() != script or not os.access(script, os.X_OK):
        return {"status": "UNCONFIGURED", "reason": "script_missing_or_not_executable"}
    with tempfile.TemporaryDirectory(prefix="triprush-junit-") as tmp:
        result, _ = run(root, [f"./scripts/verification/{gate}"], 180, {"TRIPRUSH_JUNIT_DIR": tmp})
        if result["status"] == "PASS":
            try:
                counts = junit_summary(Path(tmp))
            except (OSError, ValueError, ET.ParseError):
                return {**result, "status": "INCOMPLETE", "junit": "INVALID_OR_MISSING"}
            result.update(counts)
            if counts["failed"] or counts["skipped"] or not counts["tests"]:
                result["status"] = "INCOMPLETE"
        return result


RUNTIME_LIFETIME = 30 * 86400
BUILTIN = {
    "diff": "변경 경로의 whitespace·충돌 표식 검사",
    "harness": "tests/harness 단위·통합·합성 테스트",
    "harness-runtime": "현재 Claude Code·ECC·하네스 버전에서 기록된 실세션 smoke 증거",
    "phase0-design": "Phase 0 상세 계약·ADR·14.2 실행 증거 manifest 검사",
}


def claude_version():
    executable = shutil.which("claude")
    if not executable:
        return None
    try:
        result = subprocess.run([executable, "--version"], capture_output=True, text=True, timeout=15)
    except (OSError, subprocess.TimeoutExpired):
        return None
    match = re.search(r"\d+\.\d+\.\d+", result.stdout)
    return match[0] if result.returncode == 0 and match else None


def runtime_identity(root):
    return {"claude": claude_version(), "ecc": policy.ecc_version(), "harness": policy.runtime_version(root)}


def harness_runtime(root, config):
    """Pass only when every required live smoke passed on the current runtime and harness version."""
    from store import Store, now
    identity = runtime_identity(root)
    if not identity["claude"]:
        return {"status": "UNAVAILABLE", "identity": identity, "next_actions": ["claude CLI 설치·로그인 확인"]}
    store = Store(root)
    try:
        rows = {case: store.get("runtime", case) for case in config.get("runtime_cases", [])}
    finally:
        store.close()
    problems = {}
    for case, row in rows.items():
        if not row:
            problems[case] = "missing"
        elif row.get("status") != "PASS":
            problems[case] = "failed"
        elif any(row.get(key) != value for key, value in identity.items()):
            problems[case] = "stale_version"
        elif row.get("at", 0) < now() - RUNTIME_LIFETIME:
            problems[case] = "expired"
    status = "PASS" if rows and not problems else "FAIL"
    return {"status": status, "identity": identity, "cases": sorted(rows), "problems": problems,
            "next_actions": [f"python3 tests/harness/live_smoke.py {case}" for case in sorted(problems)]}


PLACEHOLDER = re.compile(r"\b(?:TODO|TBD|FIXME|XXX)\b|<placeholder>|lorem ipsum", re.I)
ADR_STATUS = re.compile(r"(?im)^\W*(?:status|상태)\W*[:：]\W*(accepted|proposed|superseded|deprecated|승인|제안|대체|폐기)")
ADR_SECTIONS = (r"(?im)^#+\s*(?:context|맥락|배경)", r"(?im)^#+\s*(?:decision|결정)",
                r"(?im)^#+\s*(?:consequences|결과|영향)")
EVIDENCE_ROOTS = ("docs/experiments/", policy.SPIKE_DIR)


def safe_file(root, relative):
    if not isinstance(relative, str) or relative.startswith("/") or ".." in Path(relative).parts:
        return None
    path = root / relative
    if path.is_symlink() or not path.is_file() or path.resolve() != path or not path.is_relative_to(root):
        return None
    return path


def regular_text(root, relative):
    path = safe_file(root, relative)
    if path is None or path.stat().st_size > MAX_REPORT_BYTES:
        return None
    try:
        return path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        return None


def adr_index(root, folder):
    found = {}
    directory = root / folder
    if not directory.is_dir() or directory.is_symlink():
        return found
    for path in sorted(directory.glob("[0-9][0-9][0-9][0-9]-*.md")):
        text = regular_text(root, path.relative_to(root).as_posix())
        status = ADR_STATUS.search(text or "")
        sections = text is not None and all(re.search(pattern, text) for pattern in ADR_SECTIONS)
        found[path.relative_to(root).as_posix()] = {
            "status": status[1].casefold() if status else None, "sections": sections,
            "placeholder": bool(PLACEHOLDER.search(text or "")),
        }
    return found


def check_evidence(root, entry):
    problems = []
    files = entry.get("evidence")
    if not isinstance(files, list) or not files:
        return ["evidence_missing"]
    for relative in files:
        if not isinstance(relative, str) or not relative.startswith(EVIDENCE_ROOTS):
            problems.append(f"evidence_outside_roots:{relative}")
            continue
        path = safe_file(root, relative)
        if path is None:
            problems.append(f"evidence_unreadable:{relative}")
            continue
        if relative.endswith(".xml"):
            folder = Path(tempfile.mkdtemp(prefix="triprush-evidence-"))
            try:
                shutil.copy(path, folder / "report.xml")
                counts = junit_summary(folder)
            except (OSError, ValueError, ET.ParseError):
                problems.append(f"evidence_junit_invalid:{relative}")
                continue
            finally:
                shutil.rmtree(folder, ignore_errors=True)
            if not counts["tests"] or counts["failed"] or counts["skipped"]:
                problems.append(f"evidence_junit_not_clean:{relative}")
    return problems


def phase0_design(root, config):
    """Structural and evidence consistency check of Phase 0 outputs. Human review remains required."""
    spec = config.get("phase0_design") or {}
    problems = []
    if not spec:
        return {"status": "UNCONFIGURED", "problems": ["phase0_design 요구사항이 registry에 없음"]}
    for relative in spec["documents"]:
        text = regular_text(root, relative)
        if text is None:
            problems.append(f"document_missing:{relative}")
        elif sum(bool(line.strip()) for line in text.splitlines()) < spec["min_document_lines"]:
            problems.append(f"document_too_short:{relative}")
        elif PLACEHOLDER.search(text):
            problems.append(f"document_placeholder:{relative}")
    adrs = adr_index(root, spec["adr_dir"])
    accepted = {path for path, item in adrs.items() if item["status"] in {"accepted", "승인"}}
    if not accepted:
        problems.append("adr_accepted_missing")
    for path, item in adrs.items():
        if not item["status"] or not item["sections"] or item["placeholder"]:
            problems.append(f"adr_incomplete:{path}")
    manifest_text = regular_text(root, spec["manifest"])
    try:
        manifest = json.loads(manifest_text) if manifest_text is not None else None
    except ValueError:
        manifest = None
    if not isinstance(manifest, dict):
        problems.append(f"manifest_missing_or_invalid:{spec['manifest']}")
        manifest = {}
    reviewed = manifest.get("reviewed")
    if not (isinstance(reviewed, dict) and isinstance(reviewed.get("by"), str) and reviewed["by"].strip()
            and re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(reviewed.get("at", "")))):
        problems.append("human_review_missing")
    validations = manifest.get("validations") if isinstance(manifest.get("validations"), dict) else {}
    for name in spec["validations"]:
        entry = validations.get(name)
        if not isinstance(entry, dict):
            problems.append(f"validation_missing:{name}")
            continue
        if entry.get("status") not in {"VALIDATED", "VALIDATED_WITH_LIMITS"}:
            problems.append(f"validation_not_validated:{name}")
        if not isinstance(entry.get("command"), str) or not entry["command"].strip() or entry.get("exit_code") != 0:
            problems.append(f"validation_command_or_exit:{name}")
        if not isinstance(entry.get("environment"), dict) or not entry["environment"]:
            problems.append(f"validation_environment:{name}")
        needs_adr = entry.get("status") == "VALIDATED_WITH_LIMITS" or name in spec.get("adr_required", [])
        if needs_adr and entry.get("adr") not in accepted:
            problems.append(f"validation_adr:{name}")
        if name in spec.get("resolved_required", []) and not (isinstance(entry.get("resolved"), dict) and entry["resolved"]):
            problems.append(f"validation_resolved_versions:{name}")
        problems += [f"{problem}@{name}" for problem in check_evidence(root, entry)]
    return {"status": "FAIL" if problems else "PASS", "problems": problems[:64],
            "checked": {"documents": len(spec["documents"]), "adrs": len(adrs), "validations": len(spec["validations"])},
            "next_actions": ["PROJECT_PLAN 11절·14.2절 산출물을 작성하고 실제 실행 증거를 manifest에 연결"] if problems else []}
