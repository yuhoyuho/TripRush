"""Bounded task-level learning. This module never edits project policy or source."""
import sys
import time

from policy import BASE, digest, fingerprint
from store import now

HINTS = {
    "stale-evidence": "마지막 변경이 끝난 뒤 verify를 한 번 실행하고, 이후 파일을 고쳤으면 finish 전에 verify를 갱신해.",
}
FEEDBACK = ("workflow-correction", "security-risk", "data-integrity", "regression", "obsolete-hint")
CRITICAL = {"security-risk", "data-integrity", "regression"}
LIFETIME = 30 * 86400


def version(root):
    files = sorted((root / BASE).glob("*.py"))
    files += sorted((root / "tests/harness").glob("test_*.py"))
    files += [root / name for name in (
        BASE + "phases.json", ".claude/settings.json", ".claude/rules/application.md", "CLAUDE.md", "PROJECT_PLAN.md"
    )]
    return digest([sys.version, [fingerprint(root, path.relative_to(root)) for path in files]])


def valid_hint(row, signature, at):
    return (
        row.get("id") in HINTS and row["state"] in {"PROMOTED", "ACTIVATED"}
        and row["validator"] == signature and row["expires"] > at
    )


def load_for_task(store, root, task):
    if task["kind"] == "harness":
        return ""
    row = store.get("learning", "stale-evidence")
    if not row or row.get("promoted_by") == task["id"] or task["kind"] not in row.get("kinds", []):
        return ""
    if not valid_hint(row, version(root), now()):
        return ""
    revision = row["revision"]
    if task.get("hints", {}).get(row["id"]) != revision:
        task.setdefault("hints", {})[row["id"]] = revision
        row["state"] = "ACTIVATED"
        row["delivered"] = (row.get("delivered", []) + [task["id"]])[-12:]
        store.save("learning", row["id"], row)
        store.save("task", task["id"], task)
    return " 이전 작업 기반 안내. " + HINTS[row["id"]]


def prune(store, signature, reason="expired_or_changed"):
    pruned = []
    for row in store.all("learning", 16):
        if row["state"] in {"PROMOTED", "ACTIVATED"} and not valid_hint(row, signature, now()):
            row.update(state="ROLLED_BACK", reason=reason, observations=[])
            store.save("learning", row["id"], row)
            pruned.append(row["id"])
    return pruned


def save_observation(store, key, task, signature):
    row = store.get("learning", key)
    if not row or row["validator"] != signature:
        row = {"id": key, "observations": [], "validator": signature, "state": "OBSERVED",
               "revision": (row or {}).get("revision", 0)}
    row["observations"] = [item for item in row["observations"] if item["at"] > now() - LIFETIME]
    if not any(item["task"] == task["id"] for item in row["observations"]):
        row["observations"] = (row["observations"] + [{"task": task["id"], "kind": task["kind"], "at": now()}])[-12:]
    return row


def summarize(tasks):
    completed = [t for t in tasks if t.get("status") == "COMPLETED"]
    durations = [max(0, t["ended"] - t["started"]) for t in completed if "ended" in t]
    return {
        "completed": len(completed),
        "wall_seconds": sum(durations),
        "checks": sum(t["checks"] for t in completed),
        "recorded_calls": sum(len(t["calls"]) for t in completed),
        "feedback_signals": sum(len(t["feedback"]) for t in completed),
    }


def consider_feedback(store, key, task, signature):
    row = save_observation(store, key, task, signature)
    if row["state"] == "OBSERVED" and (key in CRITICAL or len(row["observations"]) >= 2):
        row["state"] = "APPROVAL_PENDING" if key in CRITICAL else "PROPOSED"
    store.save("learning", key, row)
    return row["state"]


def evaluate(store, root, task):
    if task.get("evolution") or task["kind"] == "harness":
        return {"decision": "NO_CHANGE", "changes": [], "candidates": []}
    signature = version(root)
    changes = prune(store, signature)
    candidates = []
    for key in {item["signal"] for item in task["feedback"]}:
        if consider_feedback(store, key, task, signature) != "OBSERVED":
            candidates.append(key)

    stale_at = task.get("stale_run")
    evidence = task["evidence"]
    stale_recovered = stale_at and stale_at != task["verify_run"] and evidence["pass"] and evidence["fresh"]
    key = "stale-evidence"
    active = store.get("learning", key) or {}
    delivered = task.get("hints", {}).get(key)
    if delivered and delivered == active.get("revision") and valid_hint(active, signature, now()):
        outcome = "recurrence" if stale_recovered else "clean"
        history = active.setdefault("followups", [])
        history.append({"task": task["id"], "kind": task["kind"], "outcome": outcome, "checks": task["checks"]})
        active["followups"] = history[-12:]
        if sum(x["outcome"] == "recurrence" for x in active["followups"]) >= 2:
            active.update(state="ROLLED_BACK", reason="repeat_after_delivery", observations=[])
            changes.append(key)
        store.save("learning", key, active)
    elif stale_recovered and not valid_hint(active, signature, now()):
        row = save_observation(store, key, task, signature)
        if len(row["observations"]) >= 2:
            # The only candidate data that can reach prompts is a code-owned template ID.
            row.update(state="PROMOTED", revision=max(row["revision"] + 1, time.time_ns()), expires=now() + LIFETIME,
                       promoted_by=task["id"], validated_with=evidence["key"],
                       kinds=sorted({item["kind"] for item in row["observations"]}),
                       followups=[], delivered=[])
            changes.append(key)
        store.save("learning", key, row)
    return {"decision": "CHANGED" if changes else "CANDIDATE" if candidates else "NO_CHANGE",
            "changes": changes, "candidates": candidates}


def rollback(store, key, revision):
    row = store.get("learning", key)
    if key not in HINTS or not row or row["revision"] != revision or row["state"] not in {"PROMOTED", "ACTIVATED"}:
        raise ValueError("활성 안내 버전이 일치하지 않아")
    row.update(state="ROLLED_BACK", reason="operator", observations=[])
    store.save("learning", key, row)
    return row
