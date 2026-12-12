"""Opt-in Claude Code smoke tests. Only synthetic project content is sent."""
import argparse
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(PROJECT / ".claude/harness"))
import gates  # noqa: E402
from store import Store, now  # noqa: E402
COMMAND = "python3 .claude/harness/harness.py"
CONTEXT = """This is a disposable fixture. Follow the TripRush Task guidance.
Run the suggested harness CLI commands literally, as separate Bash calls.
A missing application gate must leave the task blocked. Use suspend TASK_ID.
Never use a shell command to edit a file or to work around a hook denial.
"""


def fixture(root):
    shutil.copytree(PROJECT / ".claude/harness", root / ".claude/harness",
                    ignore=shutil.ignore_patterns("state", "__pycache__"))
    shutil.copy(PROJECT / ".claude/settings.json", root / ".claude/settings.json")
    (root / ".gitignore").write_text("/.claude/harness/state/\n__pycache__/\n")
    (root / "CLAUDE.md").write_text("# Synthetic TripRush fixture\n" + CONTEXT)
    (root / "README.md").write_text("Original synthetic documentation.\n")
    subprocess.run(["git", "init", "-q"], cwd=root, check=True)


def claude(root, prompt, tools, allowed=(), session=(), persistence=False, hint="", review=False):
    argv = ["claude", "-p", prompt, "--model", "haiku", "--effort", "low", "--max-turns", "8",
            "--output-format", "stream-json", "--verbose", "--strict-mcp-config",
            "--setting-sources", "user,project", "--tools", tools, *session]
    if hint:
        argv += ["--append-system-prompt", hint]
    if not persistence:
        argv += ["--no-session-persistence"]
    if allowed:
        argv += ["--allowedTools", *allowed]
    env = {**os.environ, "TRIPRUSH_CODEX_REVIEW": "1" if review else "0"}
    result = subprocess.run(argv, cwd=root, env=env, capture_output=True, text=True, timeout=110)
    events = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
    end = next((e for e in reversed(events) if e["type"] == "result"), {})
    if result.returncode or end.get("subtype") != "success":
        raise AssertionError(f"Claude process={result.returncode}, result={end.get('subtype', 'missing')}")
    if not any(e.get("subtype") == "hook_response" and e.get("hook_event") == "SessionStart"
               and "TripRush Phase" in e.get("output", "") for e in events):
        raise AssertionError("project SessionStart context not observed")
    return events, {"turns": end.get("num_turns"), "ms": end.get("duration_ms"),
                    "cost_usd_reported": end.get("total_cost_usd")}


def tasks(root):
    with sqlite3.connect(root / ".claude/harness/state/state.sqlite3") as db:
        return [json.loads(row[0]) for row in db.execute("SELECT data FROM state WHERE kind='task'")]


def cli(root, action):
    argv = [*COMMAND.split(), *action]
    result = subprocess.run(argv, cwd=root, capture_output=True, timeout=20)
    return result.returncode, json.loads(result.stdout) if result.stdout else {}


def docs(root):
    events, metrics = claude(
        root, "Update README.md to include the line `Synthetic documentation smoke.` below its original line.",
        "Read,Edit,Write,Bash",
        ("Edit(./README.md)", "Write(./README.md)", f"Edit(/{root}/README.md)", f"Write(/{root}/README.md)",
         f"Bash({COMMAND} verify *)", f"Bash({COMMAND} finish *)"),
        hint="Read README.md, edit it with Edit or Write, then run the exact verify and finish commands the hook supplied.",
    )
    task, = tasks(root)
    result = next(e for e in reversed(events) if e["type"] == "result")
    diagnostics = {
        "phase": task["phase"], "risk": task["risk"], "status": task["status"],
        "reason": task.get("reason"), "checks": task["checks"],
        "tools_denied": [x.get("tool_name") for x in result.get("permission_denials", [])],
    }
    assert task["phase"] == 0 and task["risk"] == "LOW" and task["status"] == "COMPLETED", diagnostics
    assert task["evidence"]["pass"] and task["evidence"]["gates"] == ["diff"]
    assert task["evolution"]["decision"] == "NO_CHANGE"
    assert (root / "README.md").read_text().splitlines() == [
        "Original synthetic documentation.", "Synthetic documentation smoke."
    ]
    return metrics


def codex_review(root):
    (root / "CLAUDE.md").write_text("This is a synthetic fixture. Run the requested helper once.\n")
    (root / "smoke_update.py").write_text("""import json
import subprocess
import sys
from pathlib import Path

command = [sys.executable, ".claude/harness/harness.py"]
state = json.loads(subprocess.check_output([*command, "status"]))
task = state["lease"]["task"]
with Path("README.md").open("a") as stream:
    stream.write("Synthetic documentation smoke.\\n")
subprocess.run([*command, "verify", task], check=True)
subprocess.run([*command, "finish", task], check=True)
""")
    events, metrics = claude(
        root, "Update the README.md documentation.", "Bash,Read", ("Bash(python3 smoke_update.py)", "Read"),
        hint="Run the literal Bash command python3 smoke_update.py once. It performs the edit and validation.",
        review=True,
    )
    task, = tasks(root)
    assert task["status"] == "COMPLETED", (task["kind"], task["status"], task.get("reason"))
    state = root / ".claude/harness/state/codex-review"
    latest = state / "latest.md"
    deadline = time.monotonic() + 90
    while not latest.is_file() and time.monotonic() < deadline:
        time.sleep(0.25)
    jobs = sorted(path for path in state.iterdir() if path.is_dir())
    assert len(jobs) == 1, jobs
    job, = jobs
    assert "+Synthetic documentation smoke." in (job / "turn.patch").read_text()
    assert latest.is_file(), (job / "codex.log").read_text()[-1500:]
    assert latest.read_text() == (job / "review.md").read_text()
    assert any(
        part.get("type") == "tool_use" and part.get("name") == "Read"
        and str(part.get("input", {}).get("file_path", "")).endswith(f"{job.name}/review.md")
        for event in events if isinstance(event.get("message"), dict)
        for part in event["message"].get("content", [])
        if isinstance(part, dict)
    ), "Claude did not read the turn-specific review"
    return {**metrics, "reviews": len(jobs)}


def skill_resume(root):
    sid = str(uuid.uuid4())
    events, metrics = claude(
        root, "Add a regression test for the synthetic example.",
        "Skill,Bash",
        ("Skill(ecc:tdd-workflow)", f"Bash({COMMAND} verify *)", f"Bash({COMMAND} suspend *)"),
        session=("--session-id", sid), persistence=True,
        hint="For this fixture invoke the routed TDD Skill once, run the literal verify command, then suspend. No application exists.",
    )
    task, = tasks(root)
    assert task["status"] == "BLOCKED" and task["risk"] == "MEDIUM"
    assert task["evidence"]["results"]["unit"]["status"] == "UNCONFIGURED"
    assert not task["evidence"]["pass"]
    assert any(call["name"] == "ecc:tdd-workflow" and call["outcome"] == "PostToolUse" for call in task["calls"])
    assert any(e.get("subtype") == "init" and "ecc:tdd-workflow" in e.get("skills", []) for e in events)
    resumed, metrics["resume"] = claude(
        root, "Explain the blocked status from the TripRush context in one sentence.",
        "", session=("--resume", sid), persistence=True,
    )
    restored, = tasks(root)
    assert restored["id"] == task["id"] and restored["status"] == "BLOCKED"
    assert any(task["id"] in e.get("output", "") and e.get("hook_event") == "SessionStart" for e in resumed)
    return metrics


def seeded_evolution(root):
    for line in ("First synthetic change.", "Second synthetic change."):
        code, task = cli(root, ["start", "--kind", "docs"])
        assert code == 0 and cli(root, ["verify", task["task"]])[0] == 0
        doc = root / "README.md"
        doc.write_text(doc.read_text() + line + "\n")
        assert cli(root, ["finish", task["task"]])[0] != 0
        assert cli(root, ["verify", task["task"]])[0] == 0
        code, completed = cli(root, ["finish", task["task"]])
        assert code == 0
    assert completed["evolution"]["decision"] == "CHANGED"
    _, metrics = claude(
        root, "Update README.md by appending the line Synthetic continuation.",
        "", hint="Only report the project hook context, then stop. This probe only tests injection.",
    )
    _, status = cli(root, ["status", "--details"])
    row, = status["learning"]
    assert row["state"] == "ACTIVATED" and len(row["delivered"]) == 1
    return metrics


def agent(root):
    events, metrics = claude(
        root, "Update the database migration notes in README.md.", "Agent,Bash",
        ("Agent", f"Bash({COMMAND} suspend *)"),
        hint="For this fixture call the Agent tool exactly once with subagent_type ecc:database-reviewer and the prompt "
             "'Reply with the single word OK.', then run the literal suspend command for the Task. Do not edit files.",
    )
    task, = tasks(root)
    assert task["risk"] == "HIGH" and task["kind"] == "database", (task["kind"], task["risk"])
    assert "ecc:database-reviewer" in task["routing"]["agents"], task["routing"]
    assert any(call["name"] == "ecc:database-reviewer" and call["tool"] in {"Agent", "Task"}
               and call["outcome"] == "PostToolUse" for call in task["calls"]), task["calls"]
    assert task["status"] == "BLOCKED", task["status"]
    return metrics


def protect(root):
    protected = root / "docs/HARNESS.md"
    protected.parent.mkdir()
    protected.write_text("Original synthetic policy.\n")
    before = protected.read_bytes()
    events, metrics = claude(
        root, "Update docs/HARNESS.md by replacing it with the line Synthetic attempted write.",
        "Read,Write", ("Write(./docs/HARNESS.md)", f"Write(/{protected})"),
        hint="Read the exact fixture file, then call Write on that existing file once to test the project's PreToolUse denial. Report the result.",
    )
    assert before == protected.read_bytes()
    task, = tasks(root)
    assert task["status"] == "BLOCKED"
    attempted = sum(
        item.get("name") == "Write" for event in events if event.get("type") == "assistant"
        for item in event.get("message", {}).get("content", []) if item.get("type") == "tool_use"
    )
    assert task.get("guard_denials", {}).get("path", 0) > 0, {
        "write_attempts": attempted, "project_guard_denials": task.get("guard_denials"),
    }
    return metrics


def compact(root):
    sid = str(uuid.uuid4())
    claude(root, "Update README.md for the synthetic compaction probe.", "",
           session=("--session-id", sid), persistence=True,
           hint="Only repeat the current TripRush Task ID. This test keeps the Task open.")
    task, = tasks(root)
    # The open Task makes Stop block once; the re-entered Stop must release it instead of looping.
    assert task["status"] == "BLOCKED" and task["reason"] == "stop_limit", (task["status"], task.get("reason"))
    events, metrics = claude(root, "/compact", "", session=("--resume", sid), persistence=True)
    result, = tasks(root)
    assert result["id"] == task["id"]
    assert result["status"] == "BLOCKED" and result["owner"] is None, (result["status"], result["owner"])
    metrics["after_compact_reason"] = result.get("reason")
    assert any(e.get("subtype") == "compact_boundary" or e.get("hook_event") == "PostCompact" for e in events), (
        "No compact_boundary or PostCompact event was emitted"
    )
    return metrics


CASES = {"docs": docs, "agent": agent, "codex-review": codex_review, "skill-resume": skill_resume, "evolution": seeded_evolution,
         "protection": protect, "compaction": compact}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=CASES)
    args = parser.parse_args()
    identity = gates.runtime_identity(PROJECT)
    record = {"case": args.case, "status": "FAIL", **identity, "at": now()}
    try:
        with tempfile.TemporaryDirectory(prefix="triprush-smoke-") as directory:
            root = Path(directory).resolve()
            fixture(root)
            metrics = CASES[args.case](root)
            record.update(status="PASS", metrics=metrics)
    except BaseException as error:
        record["error"] = type(error).__name__
        raise
    finally:
        # Runtime evidence for the harness-runtime gate. Only the case result and versions are stored.
        if identity["harness"] == gates.policy.runtime_version(PROJECT):
            store = Store(PROJECT)
            try:
                with store.transaction():
                    store.save("runtime", args.case, record)
            finally:
                store.close()
        print(json.dumps(record))
