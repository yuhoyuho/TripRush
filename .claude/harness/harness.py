"""Claude Code hooks and TripRush's local development gate."""
import argparse
import getpass
import json
import os
import re
import shlex
import sqlite3
import subprocess
import sys
import time
import uuid
from pathlib import Path

import codex_review
import gates
import learning
import policy as p
from store import Store, TERMINAL, now

ROOT = p.ROOT
CLI = "python3 .claude/harness/harness.py"
OUTSIDE = "프로젝트 경계 밖 경로의 직접 변경이야. 이 Hook은 프로젝트 밖 쓰기를 허용하지 않아"
ID = re.compile(r"[a-zA-Z0-9_-]{1,80}\Z")
TASK_ID = re.compile(r"[0-9a-f]{12}\Z")


class Blocked(ValueError):
    """The requested transition would leave the worktree or evidence inconsistent."""


class Harness:
    def __init__(self, root):
        self.root = root
        self.config = p.registry(root)
        self.store = Store(root)

    def stage(self):
        for phase in self.config["phases"]:
            if not self.store.get("phase", str(phase["id"])):
                return phase["id"]
        return self.config["phases"][-1]["id"]

    def phase_status(self):
        result = []
        lease = self.store.get("lease", "write") or {}
        active = self.store.get("task", lease.get("task", "")) or {}
        for phase in self.config["phases"]:
            number = phase["id"]
            evidence = self.store.get("phase", str(number))
            required = any(not self.store.get("phase", str(parent)) for parent in phase["requires"])
            entry = {**phase, "status": "COMPLETED" if evidence else "BLOCKED" if required
                     else "IN_PROGRESS" if active.get("phase") == number else "VERIFICATION_PENDING" if number == 0
                     else "NOT_STARTED"}
            if evidence:
                entry["evidence"] = evidence
            result.append(entry)
        return result

    def session(self, session_id):
        return self.store.get("session", session_id) or {"id": session_id, "turn": 0, "mode": "guided"}

    def owned(self, task_id, session_id, allow_done=False):
        task = self.store.get("task", task_id)
        if not task or (task["status"] in TERMINAL and not allow_done):
            raise Blocked("작업이 없거나 이미 종료됐어")
        if task["owner"] != session_id:
            raise Blocked("이 세션이 보유한 작업이 아니야. 보유 중인 세션이나 resume 상태를 확인해")
        return task

    def start(self, session, kind, phase=None, risk="LOW", affected=()):
        with self.store.transaction():
            return self._start(session, kind, phase, risk, affected, p.snapshot(self.root))

    def _start(self, session, kind, phase, risk, affected, tree, modules=()):
        if session["mode"] == "read" and session["id"] != "manual":
            raise Blocked("읽기 전용 요청에는 변경 작업을 등록할 수 없어")
        if self.store.get("lease", "write"):
            raise Blocked("이 worktree에 미완료 작업이 있어. 현재 Task를 이어가거나 별도 worktree를 써")
        phase = self.stage() if phase is None else phase
        if any(not self.store.get("phase", str(parent)) for parent in self.config["phases"][phase]["requires"]):
            raise Blocked(f"Phase {phase} 선행 증거가 남아 있어. 현재 Phase에서 계획 검토를 진행해")
        task = {
            "id": uuid.uuid4().hex[:12], "owner": session["id"], "phase": phase,
            "affected": sorted({phase, *affected}), "modules": list(modules), "kind": kind,
            "risk": p.risk_for(kind, [], risk),
            "started": now(), "status": "IN_PROGRESS", "baseline": tree,
            "calls": [], "feedback": [], "checks": 0,
        }
        task["routing"] = p.route(self.config, phase, kind, task["risk"])
        session.update(task=task["id"], mode="change")
        self.store.save("task", task["id"], task)
        self.store.save("session", session["id"], session)
        self.store.save("lease", "write", {"task": task["id"]})
        return task

    def approve(self, task_id, paths, confirm):
        """Operator-only scope approval for protected paths. Never callable from a Claude session."""
        clean = []
        for raw in paths:
            path = raw.strip()
            parts = Path(path.rstrip("/")).parts
            probe = path + "probe" if path.endswith("/") else path
            if not path or path.startswith("/") or ".." in parts or "." in parts or not p.approvable(probe):
                raise Blocked(f"승인할 수 없는 경로야: {raw}")
            clean.append(path)
        with self.store.transaction():
            task = self.store.get("task", task_id)
            if not task or task["status"] in TERMINAL:
                raise Blocked("승인할 미완료 작업이 없어")
            if confirm(task, sorted(set(clean))) != task_id:
                raise Blocked("확인 입력이 Task ID와 달라 승인하지 않았어")
            approval = task.get("approval", {"paths": []})
            approval.update(paths=sorted({*approval["paths"], *clean}), by=getpass.getuser(), at=now())
            task["approval"] = approval
            self.store.save("task", task_id, task)
            return task

    def gate_catalog(self):
        phase = self.stage()
        registered = self.config["application_gates"]
        names = dict.fromkeys([*gates.BUILTIN, *p.APP_GATES, "phase0-fixtures",
                               *(g for item in self.config["phases"] for g in item["gates"])])
        catalog = {}
        for name in names:
            required = [item["id"] for item in self.config["phases"] if name in item["gates"]]
            builtin = name in gates.BUILTIN
            script = self.root / "scripts/verification" / name
            configured = builtin or (name in registered and script.is_file() and os.access(script, os.X_OK))
            task_level = name in {"diff", "harness", "harness-runtime", "phase0-fixtures", *p.APP_GATES}
            catalog[name] = {
                "type": "builtin" if builtin else "application",
                "configured": configured,
                "phase_completion": required,
                "applies_now": phase in required or task_level,
                "state": "READY" if configured else "UNCONFIGURED" if (phase in required or task_level)
                         else "NOT_APPLICABLE_IN_PHASE",
            }
        return {"current_phase": phase, "gates": catalog}

    def phase_check(self, number):
        phase = self.config["phases"][number]
        results = {name: gates.execute(self.root, self.config, name, []) for name in phase["gates"]}
        return {"phase": number, "gates": phase["gates"], "results": results,
                "pass": all(value["status"] == "PASS" for value in results.values()),
                "note": "읽기 전용 점검이야. Phase 완료 기록은 Task의 verify --phase-gates와 phase-complete만 남겨."}

    def resume(self, task_id, session_id):
        with self.store.transaction():
            task = self.store.get("task", task_id)
            lease = self.store.get("lease", "write")
            session = self.session(session_id)
            if session["mode"] == "read" and session_id != "manual":
                raise Blocked("읽기 전용 요청에서는 변경 작업을 재개할 수 없어")
            if not task or task["status"] in TERMINAL or not lease or lease["task"] != task_id:
                raise Blocked("재개할 미완료 작업이 없어")
            if task["owner"] not in {session_id, None}:
                raise Blocked("다른 세션이 작업을 보유 중이야. 그 세션에서 종료·중지하거나 이어가")
            if task["status"] == "VERIFYING":
                task.pop("verify_run", None)
            task.update(owner=session_id, status="IN_PROGRESS")
            session.update(task=task_id, mode="change", stop_attempts=0)
            self.store.save("task", task_id, task)
            self.store.save("session", session_id, session)
            return task

    def release(self, task, status, reason):
        task.update(status=status, reason=reason)
        if status == "BLOCKED":
            task["last_owner"] = task["owner"]
            task["owner"] = None
        else:
            task["ended"] = now()
            task.pop("baseline", None)
            self.store.forget("lease", "write")
        self.store.save("task", task["id"], task)

    def current_scope(self, task, tree):
        changed = p.changed(task["baseline"], tree)
        scope = task.get("approval", {}).get("paths", [])
        unapproved = [path for path in changed if p.protected(path) and not (p.approvable(path) and p.within(path, scope))]
        if unapproved:
            raise Blocked(f"승인 범위 밖 보호 파일 변경 {unapproved[:8]}. 사용자가 터미널에서 "
                          f"{CLI} approve {task['id']} --path <경로>로 범위를 승인해야 해. 작업 파일은 보존했어")
        if any(tree.get(path, "").startswith(("link:", "indirect", "special:")) for path in changed):
            raise Blocked("새 링크나 특수 경로의 검증 대상을 확정할 수 없어. 별도 검토가 필요해")
        return changed, p.risk_for(task["kind"], changed, task["risk"])

    def verify(self, task_id, session_id, floor=None, phase_gate=False):
        tree = p.snapshot(self.root)
        with self.store.transaction():
            task = self.owned(task_id, session_id)
            if task["status"] == "VERIFYING":
                raise Blocked("실행 중인 verify가 있어. 명령이 이미 중단됐다면 resume 후 다시 검증해")
            if floor and p.RISK.index(floor) > p.RISK.index(task["risk"]):
                task["risk"] = floor
            paths, risk = self.current_scope(task, tree)
            needed = p.gates_for(task["kind"], risk, task["phase"], paths)
            if phase_gate:
                needed = list(dict.fromkeys([*needed, *self.config["phases"][task["phase"]]["gates"]]))
            run = uuid.uuid4().hex[:12]
            phase = self.config["phases"][task["phase"]]
            task["modules"] = sorted({*task.get("modules", []), *(
                module for module in phase["modules"] if any(module in Path(path).parts for path in paths)
            )})
            task["routing"] = p.route(self.config, task["phase"], task["kind"], risk)
            task.pop("evidence", None)
            task.update(status="VERIFYING", risk=risk, verify_run=run, checks=task["checks"] + 1)
            self.store.save("task", task_id, task)
        key = p.verify_key(self.root, tree, needed)
        results = {name: gates.execute(self.root, self.config, name, paths) for name in needed}
        fresh = p.verify_key(self.root, p.snapshot(self.root), needed) == key
        evidence = {"task": task_id, "phase": task["phase"], "at": now(), "key": key, "paths": paths,
                    "risk": risk, "gates": needed, "results": results, "fresh": fresh,
                    "harness": p.digest({k: v for k, v in tree.items() if p.protected(k)}),
                    "environment": {"python": sys.version.split()[0], "os": sys.platform},
                    "executed": any("exit" in value or "runs" in value for value in results.values()),
                    "pass": fresh and all(value["status"] == "PASS" for value in results.values())}
        with self.store.transaction():
            task = self.owned(task_id, session_id)
            if task.get("verify_run") != run or task["status"] != "VERIFYING":
                raise Blocked("더 최근 검증 실행이 있어 이번 증거를 저장할 수 없어")
            task.update(evidence=evidence, status="IN_PROGRESS")
            self.store.save("task", task_id, task)
        return evidence

    def ready(self, task, tree, phase_gate=False):
        if task["status"] == "VERIFYING":
            raise Blocked("현재 검증이 끝날 때까지 완료할 수 없어")
        _, risk = self.current_scope(task, tree)
        evidence = task.get("evidence") or {}
        expected = p.gates_for(task["kind"], risk, task["phase"], evidence.get("paths", []))
        if phase_gate:
            expected += self.config["phases"][task["phase"]]["gates"]
        if not evidence.get("pass") or not set(expected) <= set(evidence["gates"]):
            raise Blocked("필수 게이트 미충족. 검증 명령 결과에서 실패·미설정 항목을 확인해")
        if evidence["key"] != p.verify_key(self.root, tree, evidence["gates"]):
            with self.store.transaction():
                current = self.store.get("task", task["id"])
                if current == task:
                    current["stale_run"] = task["verify_run"]
                    self.store.save("task", task["id"], current)
            raise Blocked("검증 이후 소스나 실행 환경이 달라졌어. 다시 검증해")
        return evidence

    def finish(self, task_id, session_id, phase_gate=False):
        tree = p.snapshot(self.root)
        task = self.owned(task_id, session_id)
        evidence = self.ready(task, tree, phase_gate)
        with self.store.transaction():
            current = self.owned(task_id, session_id)
            if current != task or p.snapshot(self.root) != tree:
                raise Blocked("완료 판정 중 작업이 바뀌었어. 다시 확인해")
            if phase_gate:
                phase = self.config["phases"][task["phase"]]
                if self.store.get("phase", str(phase["id"])) or any(
                    not self.store.get("phase", str(parent)) for parent in phase["requires"]
                ):
                    raise Blocked("이미 완료했거나 선행 Phase 증거가 없어")
                evidence["retrospective"] = learning.summarize(
                    [item for item in self.store.all("task", 96) if item["phase"] == phase["id"]]
                )
                self.store.save("phase", str(phase["id"]), evidence)
            current["evolution"] = learning.evaluate(self.store, self.root, current)
            self.release(current, "COMPLETED", "verified")
            self.store.trim()
            return current

    def describe(self, session, task, stage=None, advisory=""):
        if not task:
            text = f"TripRush Phase {self.stage() if stage is None else stage}. {advisory}"
            if session.get("mode") == "read":
                return text + " 읽기 전용 요청. 변경과 학습 승격을 하지 마."
            return text + f" 변경 의도가 확인되면 {CLI} start --kind <유형>. 기존 작업은 status에서 확인."
        stage = task["phase"]
        ident = task["id"]
        route = p.route(self.config, stage, task["kind"], task["risk"])
        needed = p.gates_for(task["kind"], task["risk"], stage, [])
        modules = task.get("modules", [])
        return (
            f"TripRush Phase {stage} / Task {ident} ({task['kind']}, {task['risk']}; 영향 Phase {task['affected']}, {modules}). "
            f"{advisory} 필요한 경우 설치 후보 Skill {route['skills']} 및 독립 리뷰 {route['agents']}를 호출해. "
            f"미확인/미설치 {route['unavailable']}는 기획서 §10–11과 실제 gate로 대체해. "
            f"최종 변경 후 {CLI} verify {ident} → {CLI} finish {ident}. 예상 검사 {needed}. "
            f"진행 불가면 {CLI} suspend {ident}."
        )

    def scope_advice(self, notes, affected, phase):
        advice = []
        if "phase_completion" in notes:
            advice.append(f"Phase 완료 요청이야. {CLI} phase-check로 미충족 게이트를 먼저 확인하고, 실제 산출물이 "
                          f"충족된 경우에만 verify <Task> --phase-gates → phase-complete <Task>.")
        later = [n for n in affected if n > phase and any(
            not self.store.get("phase", str(parent)) for parent in self.config["phases"][n]["requires"])]
        if later:
            advice.append(f"요청이 선행 조건이 남은 Phase {later}의 범위를 포함해. 현재 Phase {phase}에서 할 범위를 사용자와 확인해.")
        return " ".join(advice)

    def notification(self, session_id):
        """A background-task event is not user intent. Keep mode, Task link, baseline and turn unchanged."""
        session = self.session(session_id)
        task = self.store.get("task", session.get("task", "")) or {}
        selected = task if (session.get("mode") == "change" and task.get("owner") == session_id
                            and task.get("status") not in TERMINAL) else None
        return self.describe(session, selected, advisory="백그라운드 작업 알림이야. 사용자 입력이 아니라 세션 모드와 Task를 유지했어.")

    def prompt(self, session_id, prompt, permission_mode):
        if p.is_notification(prompt):
            return self.notification(session_id)
        mode, kind = p.classify(prompt)
        notes = p.scope_notes(prompt)
        if permission_mode == "plan":
            mode = "read"
        with self.store.transaction():
            session = self.session(session_id)
            session.update(turn=session["turn"] + 1, mode="guided" if mode == "resume" else mode, stop_attempts=0)
            session.pop("baseline", None)
            session.pop("task", None)
            lease = self.store.get("lease", "write")
            task = self.store.get("task", lease["task"]) if lease else None
            advisory = ""
            selected = None
            if not task:
                tree = p.snapshot(self.root)
                if mode == "change" and "out_of_scope" in notes:
                    session.update(mode="guided")
                    advisory = ("기획서 2절의 MVP 범위 밖(회원·인증·결제·예약 확정·재고 쓰기 등) 요청일 수 있어. "
                                "자동 등록하지 않았어. 사용자 의도를 확인한 뒤에만 start를 실행해.")
                elif mode == "change":
                    requested = p.phase_mentions(prompt)
                    phase = requested[0] if len(requested) == 1 else None
                    affected, modules = p.impact(prompt, kind)
                    try:
                        selected = self._start(session, kind, phase, "LOW", affected, tree, modules)
                        advisory = self.scope_advice(notes, affected, selected["phase"])
                    except Blocked as error:
                        session.update(mode="guided")
                        advisory = str(error)
                elif mode == "resume":
                    advisory = f"이어갈 미완료 Task가 없어. {CLI} status로 확인하고 새 작업이면 의도를 확인해."
                elif "phase_completion" in notes:
                    advisory = self.scope_advice(notes, [], self.stage())
                if not selected:
                    session["baseline"] = tree
            elif mode != "read" and task["owner"] == session_id:
                selected = task
                session.update(task=task["id"], mode="change")
                advisory = "같은 작업의 연장인지 확인해. 새로운 작업은 현재 Task를 먼저 정리해."
            elif mode != "read":
                advisory = f"미완료 Task {task['id']} ({task['status']}). 같은 작업이면 {CLI} resume {task['id']}."
            if selected:
                advisory += learning.load_for_task(self.store, self.root, selected)
            self.store.save("session", session_id, session)
            self.store.trim()
            return self.describe(session, selected, advisory=advisory)

    def edit(self, session_id, payload):
        session = self.session(session_id)
        path = payload.get("tool_input", {}).get("file_path") or payload.get("tool_input", {}).get("notebook_path")
        if not isinstance(path, str):
            return "변경 대상 경로를 확인할 수 없어"
        candidate = Path(payload["cwd"]) / path
        if not all(item.is_relative_to(self.root) for item in (Path(os.path.abspath(candidate)), candidate.resolve())):
            return OUTSIDE
        if session.get("mode") != "change" or not session.get("task"):
            return "변경 작업이 활성화되지 않았어. 사용자 의도와 Task를 확인해"
        task = self.owned(session["task"], session_id)
        candidate = Path(payload["cwd"]) / path
        scope = task.get("approval", {}).get("paths", [])
        for item in (Path(os.path.abspath(candidate)), candidate.resolve()):
            if not item.is_relative_to(self.root):
                return OUTSIDE
            relative = item.relative_to(self.root).as_posix()
            if p.protected(relative) and item != Path(os.path.abspath(candidate)):
                return "링크를 통한 보호 경로 변경이야"
            if p.protected(relative) and not (p.approvable(relative) and p.within(relative, scope)):
                return "보호 경로의 직접 변경이야. 사용자가 approve로 이 Task의 범위를 승인해야 해"
        return None

    def record_call(self, session_id, payload):
        tool = payload.get("tool_name")
        args = payload.get("tool_input", {})
        name = args.get("skill") if tool == "Skill" else args.get("subagent_type")
        if not isinstance(name, str) or not re.fullmatch(r"ecc:[a-z0-9-]{1,70}", name):
            return
        with self.store.transaction():
            session = self.session(session_id)
            task = self.store.get("task", session.get("task", "")) or {}
            if task.get("owner") != session_id or task.get("status") in TERMINAL or len(task["calls"]) >= 12:
                return
            item = {"name": name, "tool": tool, "outcome": payload["hook_event_name"]}
            if item not in task["calls"]:
                task["calls"].append(item)
                self.store.save("task", task["id"], task)

    def stop(self, session_id, active):
        session = self.session(session_id)
        baseline = session.get("baseline")
        task = self.store.get("task", session.get("task", "")) or {}
        reason = None
        if session.get("mode") == "change" and task.get("owner") == session_id and task["status"] not in TERMINAL:
            reason = f"Task {task['id']} 미완료. 사용자 요청을 충족한 뒤 실제 verify/finish를 실행해. 진행 불가면 suspend."
        elif baseline is not None and not self.store.get("lease", "write") and p.changed(baseline, p.snapshot(self.root)):
            reason = "등록된 변경 작업 없이 작업 트리가 달라졌어. 사용자 변경은 보존하고 범위와 원인을 보고해."
        with self.store.transaction():
            latest = self.session(session_id)
            if latest["turn"] != session["turn"]:
                return None
            if latest.get("evaluated") != latest["turn"]:
                latest["evaluated"] = latest["turn"]
                self.store.save("session", session_id, latest)
            if not reason:
                if latest.pop("baseline", None) is not None:
                    self.store.save("session", session_id, latest)
                return None
            if active or latest.get("stop_attempts", 0):
                if latest.pop("baseline", None) is not None:
                    self.store.save("session", session_id, latest)
                current = self.store.get("task", task.get("id", "")) or {}
                if current.get("owner") == session_id and current.get("status") not in TERMINAL:
                    self.release(current, "BLOCKED", "stop_limit")
                return None
            latest["stop_attempts"] = 1
            self.store.save("session", session_id, latest)
        return {"decision": "block", "reason": reason}

    def interrupted(self, session_id, event):
        with self.store.transaction():
            lease = self.store.get("lease", "write") or {}
            task = self.store.get("task", lease.get("task", "")) or {}
            if task.get("owner") == session_id and task["status"] not in TERMINAL:
                self.release(task, "BLOCKED", event)

    def review_event(self, event, ident, data):
        try:
            if event == "UserPromptSubmit":
                session = self.session(ident)
                lease = self.store.get("lease", "write")
                task = self.store.get("task", lease["task"]) if lease else None
                track = session["mode"] != "read" and (not task or task["owner"] == ident)
                codex_review.begin(self.root, session, track)
            elif event == "Stop":
                if not data.get("background_tasks"):
                    session = self.session(ident)
                    task = self.store.get("task", session.get("task", "")) or {}
                    chain = task.get("status") == "COMPLETED" and not self.store.get("lease", "write")
                    job = codex_review.finish(self.root, session, wait=chain)
                    if job:
                        report = (job / "review.md").relative_to(self.root)
                        if not (self.root / report).is_file():
                            reason = f"Codex 리뷰 결과를 대기 시간 내 받지 못했어. {report.parent}/codex.log 경로와 미반영 상태를 최종 답변에 알려."
                        else:
                            reason = (
                                f"같은 사용자 요청의 Codex 리뷰가 저장됐어. {report}를 읽고 현재 코드와 대조해. "
                                "리뷰는 참고 자료야. 원래 요청 범위에 속하고 확인된 지적만 고쳐. "
                                f"수정이 필요하면 먼저 {CLI} start --kind {task['kind']} --phase {task['phase']} "
                                f"--risk {task['risk']} 로 후속 Task를 열고 기존 권한과 검증 절차대로 verify/finish 해. "
                                "수정 사항이 없다면 바로 마무리하고, 최종 답변에 반영 여부와 검증 결과를 알려."
                            )
                        return {"decision": "block", "reason": reason}
            else:
                codex_review.pending_path(self.root, ident).unlink(missing_ok=True)
        except (OSError, ValueError, subprocess.SubprocessError, sqlite3.Error) as error:
            print(f"TripRush Codex 리뷰 {event}: {type(error).__name__}", file=sys.stderr)

    def hook(self, data):
        event = data["hook_event_name"]
        ident = data["session_id"]
        if not ID.fullmatch(ident):
            raise Blocked("잘못된 세션 식별자")
        output = None
        if event == "SessionStart":
            env_file = os.environ.get("CLAUDE_ENV_FILE")
            if env_file:
                with open(env_file, "a") as stream:
                    stream.write(f"\nexport TRIPRUSH_SESSION={shlex.quote(ident)}\n")
            lease = self.store.get("lease", "write") or {}
            task = self.store.get("task", lease.get("task", "")) or {}
            previous = self.session(ident)
            if data.get("source") == "resume" and task and previous.get("mode") != "read":
                if (task.get("last_owner") == ident or previous.get("task") == task["id"]) and task["owner"] in {None, ident}:
                    task = self.resume(task["id"], ident)
            note = f"TripRush Phase {self.stage()}. {CLI} status."
            if task and task["owner"] in {None, ident}:
                note += f" 미완료 Task {task['id']} / {task['status']}."
            output = {"hookSpecificOutput": {"hookEventName": event, "additionalContext": note}}
        elif event == "UserPromptSubmit":
            summary = self.prompt(ident, data.get("prompt", ""), data.get("permission_mode"))
            if not p.is_notification(data.get("prompt", "")):
                # A notification continues the current turn, so the turn's review snapshot is kept.
                self.review_event(event, ident, data)
            output = {"hookSpecificOutput": {"hookEventName": event, "additionalContext": summary}}
        elif event == "PreToolUse":
            denial = self.edit(ident, data)
            if denial:
                with self.store.transaction():
                    session = self.session(ident)
                    task = self.store.get("task", session.get("task", "")) or {}
                    if task.get("owner") == ident and task.get("status") not in TERMINAL:
                        attempts = task.setdefault("guard_denials", {})
                        category = "path" if denial.startswith(("프로젝트 경계", "보호 경로")) else "task"
                        attempts[category] = min(99, attempts.get(category, 0) + 1)
                        self.store.save("task", task["id"], task)
                output = {"hookSpecificOutput": {"hookEventName": event, "permissionDecision": "deny",
                                                "permissionDecisionReason": denial}}
        elif event in {"PostToolUse", "PostToolUseFailure"}:
            self.record_call(ident, data)
        elif event == "Stop":
            output = self.stop(ident, data.get("stop_hook_active", False))
            if output is None:
                output = self.review_event(event, ident, data)
        elif event in {"SessionEnd", "StopFailure"}:
            self.review_event(event, ident, data)
            self.interrupted(ident, event)
        elif event == "Interrupt":
            self.review_event(event, ident, data)
        return output


def parser():
    command = argparse.ArgumentParser(description=__doc__)
    sub = command.add_subparsers(dest="action", required=True)
    sub.add_parser("hook")
    status = sub.add_parser("status")
    status.add_argument("--details", action="store_true")
    feedback = sub.add_parser("feedback")
    feedback.add_argument("task")
    feedback.add_argument("--signal", required=True, choices=learning.FEEDBACK)
    rollback = sub.add_parser("rollback-hint")
    rollback.add_argument("signal", choices=learning.HINTS)
    rollback.add_argument("--revision", required=True, type=int)
    approve = sub.add_parser("approve")
    approve.add_argument("task")
    approve.add_argument("--path", action="append", required=True)
    sub.add_parser("gates")
    check = sub.add_parser("phase-check")
    check.add_argument("--phase", type=int, choices=range(7))
    recover = sub.add_parser("recover")
    recover.add_argument("task")
    recover.add_argument("--owner", required=True)
    start = sub.add_parser("start")
    start.add_argument("--kind", required=True, choices=p.KINDS)
    start.add_argument("--phase", type=int, choices=range(7))
    start.add_argument("--risk", choices=p.RISK[1:], default="LOW")
    for name in ("verify", "finish", "resume", "suspend", "cancel", "phase-complete"):
        action = sub.add_parser(name)
        action.add_argument("task")
        if name == "verify":
            action.add_argument("--risk", choices=p.RISK[1:])
            action.add_argument("--phase-gates", action="store_true")
    return command


def emit(data):
    print(json.dumps(data, ensure_ascii=False))


def main():
    started = time.monotonic()
    args = parser().parse_args()
    event = None
    harness = None
    try:
        if args.action == "hook":
            data = json.load(sys.stdin)
            event = data.get("hook_event_name")
        harness = Harness(ROOT)
        ident = os.getenv("TRIPRUSH_SESSION", "manual")
        if not ID.fullmatch(ident):
            raise Blocked("세션 식별자가 잘못됐어")
        if args.action == "hook":
            output = harness.hook(data)
            if output:
                emit(output)
            return 0
        if args.action == "status":
            phases = harness.phase_status()
            tasks = harness.store.all("task", 12)
            candidates = harness.store.all("learning", 16)
            if args.details:
                tasks = [{k: v for k, v in task.items() if k != "baseline"} for task in tasks]
            else:
                phases = [{k: phase[k] for k in ("id", "status")} for phase in phases]
                tasks = [{k: task[k] for k in ("id", "phase", "kind", "risk", "status", "owner")} for task in tasks]
                candidates = [{k: row.get(k) for k in ("id", "state", "revision")} for row in candidates]
            emit({"current_phase": harness.stage(), "phases": phases, "lease": harness.store.get("lease", "write"),
                  "learning": candidates, "tasks": tasks})
            return 0
        if args.action == "start":
            task = harness.start(harness.session(ident), args.kind, args.phase, args.risk)
            emit({"task": task["id"], "summary": harness.describe(harness.session(ident), task)})
            return 0
        if args.action == "gates":
            emit(harness.gate_catalog())
            return 0
        if args.action == "phase-check":
            result = harness.phase_check(harness.stage() if args.phase is None else args.phase)
            emit(result)
            return 0 if result["pass"] else 1
        if args.action == "rollback-hint":
            with harness.store.transaction():
                result = learning.rollback(harness.store, args.signal, args.revision)
            emit(result)
            return 0
        if not TASK_ID.fullmatch(args.task):
            raise Blocked("형식이 잘못된 작업 식별자")
        if args.action == "feedback":
            with harness.store.transaction():
                result = harness.store.get("task", args.task)
                if not result or result["status"] in {"CANCELLED", "FAILED"}:
                    raise Blocked("피드백을 연결할 개발 작업이 없어")
                if not any(item["signal"] == args.signal for item in result["feedback"]):
                    result["feedback"].append({"signal": args.signal, "at": now()})
                    if result["kind"] != "harness" and (
                        result["status"] == "COMPLETED" or args.signal in learning.CRITICAL
                    ):
                        learning.consider_feedback(harness.store, args.signal, result, learning.version(ROOT))
                    harness.store.save("task", args.task, result)
        elif args.action == "approve":
            if ident != "manual" or os.getenv("CLAUDECODE") or not (sys.stdin.isatty() and sys.stdout.isatty()):
                raise Blocked("approve는 Claude 세션 밖의 사용자 터미널에서만 실행할 수 있어")

            def confirm(task, paths):
                print(f"Task {task['id']} ({task['kind']}, {task['risk']}) 보호 경로 변경 승인 범위:")
                for path in paths:
                    print(f"  {path}")
                return input("승인하려면 Task ID를 다시 입력: ").strip()

            result = harness.approve(args.task, args.path, confirm)
        elif args.action == "recover":
            if ident != "manual":
                raise Blocked("recover는 Claude 밖에서 종료된 소유 세션을 확인한 운영자용이야")
            with harness.store.transaction():
                result = harness.owned(args.task, args.owner)
                harness.release(result, "BLOCKED", "operator_recovery")
        elif args.action in {"verify", "finish", "phase-complete", "suspend", "cancel"} and (
            ident != "manual" and harness.session(ident)["mode"] == "read"
        ):
            raise Blocked("읽기 전용 요청에서는 변경 작업의 상태를 변경할 수 없어")
        elif args.action == "verify":
            result = harness.verify(args.task, ident, args.risk, args.phase_gates)
            emit(result)
            return 0 if result["pass"] else 1
        elif args.action in {"finish", "phase-complete"}:
            result = harness.finish(args.task, ident, args.action == "phase-complete")
        elif args.action == "resume":
            result = harness.resume(args.task, ident)
        else:
            with harness.store.transaction():
                result = harness.owned(args.task, ident)
                harness.release(result, "BLOCKED" if args.action == "suspend" else "CANCELLED", args.action)
        emit({k: v for k, v in result.items() if k != "baseline"})
        return 0
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, sqlite3.Error) as error:
        reason = str(error) if isinstance(error, Blocked) else type(error).__name__
        if args.action == "hook":
            if event == "Stop" and not data.get("stop_hook_active", False):
                emit({"decision": "block", "reason": "TripRush 검증 상태를 읽을 수 없어. 상태를 확인해."})
                return 0
            print(f"TripRush Hook {event or 'input'}: {reason} ({int((time.monotonic()-started)*1000)} ms)", file=sys.stderr)
            return 2 if event == "PreToolUse" else 1
        print(reason, file=sys.stderr)
        return 1
    finally:
        if harness:
            harness.store.close()


if __name__ == "__main__":
    sys.exit(main())
