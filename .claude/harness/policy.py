"""TripRush routing, scope and reproducible gate inputs."""
import hashlib
import json
import os
import platform
import re
import shutil
import stat
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BASE = ".claude/harness/"
RISK = ("READ_ONLY", "LOW", "MEDIUM", "HIGH")
KINDS = ("docs", "feature", "fix", "test", "design", "build", "database",
         "security", "concurrency", "integration", "performance", "harness")
ROUTES = {
    "fix": ("ecc:tdd-workflow",), "test": ("ecc:tdd-workflow",),
    "design": ("ecc:architecture-decision-records",), "build": ("ecc:verification-loop",),
    "database": ("ecc:database-migrations",), "security": ("ecc:security-review",),
    "concurrency": ("ecc:latency-critical-systems",), "integration": ("ecc:springboot-patterns",),
    "performance": ("ecc:benchmark",), "harness": ("ecc:agent-harness-construction",),
}
HIGH_KINDS = {"database", "security", "concurrency", "integration", "harness"}
HIGH_PATH = re.compile(
    r"(^|[/._-])(auth|security|migration|migrations|db|offer|price|transaction|deadline|"
    r"bulkhead|resilience|supplier|executor|cache|infra|deploy)([/._-]|$)|"
    r"(?:auth|security|pricecheck|transaction|deadline|bulkhead|supplier|executor|migration|circuitbreaker|restclient|thread|cache)"
)
PROTECTED = (".claude/", ".github/", "tests/harness/", "scripts/verification/",
             "CLAUDE.md", "AGENTS.md", "PROJECT_PLAN.md", "docs/HARNESS.md", ".gitignore", ".git/", ".mcp.json", ".env", "mise.toml", ".tool-versions")
# Operating-system metadata that no build, test or hook reads. Only regular files with these exact names are skipped.
OS_METADATA = frozenset({".DS_Store", "Thumbs.db", "ehthumbs.db", "desktop.ini"})
# Harness-owned infrastructure. Changes here are verified by the harness suites, not by application tests.
HARNESS_AREA = (".claude/", "tests/harness/", "scripts/verification/", "CLAUDE.md", "AGENTS.md",
                "PROJECT_PLAN.md", "docs/HARNESS.md", ".gitignore")
# Phase 0 executable technical-validation fixtures (PROJECT_PLAN 14.2). Verified by the phase0-fixtures gate.
SPIKE_DIR = "spikes/phase0/"
NEVER_APPROVABLE = (".git/", BASE + "state/")
APP_GATES = ("unit", "integration", "critical")


def registry(root=ROOT):
    return json.loads((root / BASE / "phases.json").read_text())


def protected(path):
    return path.startswith(".env.") or any(path == item.rstrip("/") or (item.endswith("/") and path.startswith(item))
               for item in PROTECTED)


def is_doc(path):
    # Design records and experiment data under docs/ (any format) are documents, not build inputs.
    if path.startswith("docs/") and not protected(path):
        return True
    return path.lower().endswith((".md", ".txt", ".rst")) and Path(path).parent == Path(".")


def area(path):
    if any(path == item.rstrip("/") or (item.endswith("/") and path.startswith(item)) for item in HARNESS_AREA):
        return "harness"
    if is_doc(path):
        return "doc"
    if path.startswith(SPIKE_DIR):
        return "spike"
    return "app"


def approvable(path):
    return protected(path) and not any(path == item.rstrip("/") or path.startswith(item) for item in NEVER_APPROVABLE)


def within(path, scope):
    return any(path == item or (item.endswith("/") and path.startswith(item)) for item in scope)


NEGATION = re.compile(
    r"\b(?:read.only|do not (?:change|modify|edit|write)|don't (?:change|modify|edit|write))\b"
    r"|(?:수정|변경|편집)하지 ?마|(?:수정|변경|편집)하지 ?말|고치지 ?마|고치지 ?말|수정 없이|파일은 건드리지|읽기 전용"
)
# A Korean request needs a request ending. A bare noun such as "수정 사항" is not a request.
KO_END = r"(?:해|하자|하라|해줘|해 줘|해주세요|해 주세요|해라|할래| 부탁|합시다|하세요)"
CHANGE = re.compile(
    r"\b(?:implement|add|edit|write|create|fix|update|refactor|remove|delete|migrate|build|make|complete"
    r"|finish|resolve|rename|draft|proceed with|work on|set up)\b"
    rf"|(?:구현|추가|수정|고쳐|리팩터링|갱신|작성|삭제|변경|해결|완료|진행|구성|등록|적용|반영|개선){KO_END}"
    r"|만들어|만들자|고쳐 ?줘|바꿔"
)
READ = re.compile(
    r"\b(?:explain|review|analy[sz]e|describe|summari[sz]e|inspect|check|verify|validate|evaluate|assess"
    r"|show|list|tell me|what|why|how)\b"
    rf"|(?:설명|분석|검토|리뷰|요약|확인|검증|평가|점검|조사|비교|진단){KO_END}|알려|보여|뭐야|무엇|어떻게"
)
READ_FIRST = re.compile(
    r"^(?:지금 |우선 |일단 )?(?:읽기 전용|설명|질문|리뷰|분석|검토|요약)"
    r"|^(?:please )?(?:explain|review|analy[sz]e|describe|summari[sz]e|inspect|check|verify|validate|what|why|how)\b"
)
FOLLOW_UP_CHANGE = re.compile(
    r"\b(?:and|then) (?:fix|update|edit|implement|add|change)\b|(?:하고|한 뒤|한 후) ?(?:수정|고쳐|구현|추가)"
)
RESUME = re.compile(r"이어서|이어 ?가|계속 ?(?:진행|해)|재개|\b(?:resume|continue|pick up)\b")
OUT_OF_SCOPE = re.compile(
    r"회원 ?가입|회원 ?(?:시스템|기능)|로그인|결제|쿠폰|프로모션|예약 확정|재고 차감|재고 홀드"
    r"|\b(?:sign.?up|log.?in|payment|checkout|coupon|booking confirmation)\b"
)
PHASE_COMPLETE = re.compile(r"(?:phase|단계)\s*[0-6]\S*\s*완료|\bcomplete (?:the )?phase\b|phase-complete")
KIND_KEYWORDS = (
    ("harness", r"harness|하네스"),
    ("design", r"\badrs?\b|설계|아키텍처|architecture|\bdesign\b|상세 계약|계약 문서"),
    ("database", r"flyway|migration|ddl|마이그레이션|스키마"),
    ("security", r"\bauth|security|인증|인가|보안|회원 ?가입|로그인|sign.?up|log.?in"),
    ("concurrency", r"동시성|트랜잭션|bulkhead|deadline|concurren|executor|병렬"),
    ("integration", r"제휴사|supplier|wiremock|외부 연동|webhook|restclient|http ?client"),
    ("performance", r"k6|부하|performance|벤치마크|benchmark"),
    ("build", r"gradle|빌드|dependencies|의존성 해석|\bbuild\b"),
    ("test", r"테스트|\btests?\b"),
    ("fix", r"고쳐|버그|오류|에러|\bfix\b|\bbug\b|\berror\b|해결"),
    ("design", r"(?:phase|단계)\s*0"),
    ("docs", r"문서|readme|\bdocs?\b|\.md\b"),
)


# Claude Code delivers background-task results as a queued command whose whole prompt is one notification block.
NOTIFICATION = re.compile(r"\A\s*<task-notification>.*</task-notification>\s*\Z", re.S)


def is_notification(prompt):
    return isinstance(prompt, str) and bool(NOTIFICATION.match(prompt))


def last_match(pattern, text):
    found = [match.start() for match in pattern.finditer(text)]
    return found[-1] if found else -1


def classify(prompt):
    """Return (mode, kind) with mode in read, change, resume or guided.

    This only proposes a Task. verify recomputes the risk and gates from the actually changed paths.
    """
    text = prompt.casefold().strip()
    if NEGATION.search(text):
        return "read", "docs"
    change, read = last_match(CHANGE, text), last_match(READ, text)
    if RESUME.search(text) and read <= change:
        return "resume", "docs"
    if READ_FIRST.search(text) and not FOLLOW_UP_CHANGE.search(text):
        return "read", "docs"
    if change < 0 and read < 0:
        return "guided", "docs"
    # Korean puts the governing predicate last: a later read verb wins over an earlier change verb.
    if read > change:
        return "read", "docs"
    return "change", next((kind for kind, pattern in KIND_KEYWORDS if re.search(pattern, text)), "feature")


def scope_notes(prompt):
    text = prompt.casefold()
    return [name for name, pattern in (("out_of_scope", OUT_OF_SCOPE), ("phase_completion", PHASE_COMPLETE))
            if pattern.search(text)]


def phase_mentions(prompt):
    return sorted({int(n) for n in re.findall(r"(?:phase\s*|단계\s*)([0-6])(?!\d)", prompt, re.I)})


def impact(prompt, kind):
    text = prompt.casefold()
    modules = sorted(name for name in ("catalog", "detail", "offer", "review")
                     if re.search(rf"\b{name}\b", text))
    phases = set(phase_mentions(text))
    subjects = {
        1: r"flyway|ddl|wiremock|api 계약|마이그레이션|\bapi\b|controller|컨트롤러|엔드포인트|endpoint",
        2: r"bulkhead|circuit.breaker|fallback|복원력",
        3: r"caffeine|cache|캐시",
        4: r"executor|병렬|동시성",
        5: r"k6|prometheus|grafana|부하 실험",
    }
    if kind != "docs":
        phases.update(phase for phase, pattern in subjects.items() if re.search(pattern, text))
    return sorted(phases), modules


def risk_for(kind, paths, floor="LOW"):
    levels = [RISK.index(floor)]
    if kind in HIGH_KINDS or any(protected(p) or HIGH_PATH.search(p.lower()) for p in paths):
        levels.append(3)
    elif kind != "docs" or any(not is_doc(p) for p in paths):
        levels.append(2)
    return RISK[max(levels)]


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=True).encode()).hexdigest()


def fingerprint(root, path):
    current = root / path
    if current.parent.resolve() != current.parent or not current.is_relative_to(root):
        return "indirect"
    try:
        mode = current.lstat().st_mode
        if stat.S_ISLNK(mode):
            return "link:" + digest(os.readlink(current))
        if stat.S_ISREG(mode):
            with current.open("rb") as stream:
                return f"{mode & 0o111}:{hashlib.file_digest(stream, 'sha256').hexdigest()}"
        return f"special:{mode}"
    except FileNotFoundError:
        return "missing"


def git_paths(root):
    result = subprocess.run(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
        cwd=root, capture_output=True, check=True, timeout=2,
    )
    return {os.fsdecode(p) for p in result.stdout.split(b"\0") if p}


def os_metadata(root, path):
    if Path(path).name not in OS_METADATA:
        return False
    try:
        return stat.S_ISREG((root / path).lstat().st_mode)
    except OSError:
        return False


def snapshot(root):
    paths = git_paths(root)
    # Settings or verification inputs can be excluded by local Git configuration.
    for path in (".claude/settings.local.json", ".mcp.json", ".env"):
        if os.path.lexists(root / path):
            paths.add(path)
    paths.update(path.name for path in root.glob(".env.*"))
    if (root / "scripts/verification").is_dir():
        paths.update(path.relative_to(root).as_posix() for path in (root / "scripts/verification").glob("*"))
    return {path: fingerprint(root, path) for path in sorted(paths)
            if not path.startswith(BASE + "state/") and not os_metadata(root, path)}


def plain(value):
    return value == "missing" or bool(re.fullmatch(r"\d+:[0-9a-f]{64}", value))


def changed(before, after):
    # Baselines written before OS metadata was excluded may still hold those files. A regular file or absence on
    # both sides is metadata noise; a link, special file or indirect path under the same name still counts.
    return sorted(p for p in before.keys() | after.keys()
                  if before.get(p, "missing") != after.get(p, "missing") and not (
                      Path(p).name in OS_METADATA and plain(before.get(p, "missing")) and plain(after.get(p, "missing"))))


def verify_key(root, tree, gates):
    tools = [sys.version, sys.executable, platform.platform(), os.getenv("JAVA_HOME"),
             os.getenv("GRADLE_OPTS"), os.getenv("JAVA_TOOL_OPTIONS")]
    for name, flags in (("java", ["-version"]), ("docker", ["version", "--format", "{{.Server.Version}}"])):
        executable = shutil.which(name)
        if executable and any(g not in {"diff", "harness"} for g in gates):
            try:
                result = subprocess.run([executable, *flags], capture_output=True, timeout=3)
                tools.append([executable, result.returncode, digest((result.stdout + result.stderr).hex())])
            except (OSError, subprocess.TimeoutExpired):
                tools.append([executable, "unavailable"])
    return digest([tree, gates, tools])


def gates_for(kind, risk, phase, paths):
    """Task gates from the actually changed paths. Phase completion adds the registry's phase gates."""
    if risk == "LOW":
        return ["diff"]
    areas = {area(path) for path in paths}
    needed = ["diff"]
    if kind == "harness" or "harness" in areas or (phase == 0 and kind == "design" and areas <= {"doc"}):
        needed.append("harness")
    if "harness" in areas and risk == "HIGH" and any(path.startswith((BASE, ".claude/settings")) for path in paths):
        # Hook and dispatcher code must be proven again in the current Claude Code runtime.
        needed.append("harness-runtime")
    if "spike" in areas:
        needed.append("phase0-fixtures")
    if "app" in areas or (not paths and kind not in {"harness", "design", "docs"}):
        needed += ["unit", "integration"] + (["critical"] if risk == "HIGH" else [])
    return needed


def runtime_version(root):
    """Digest of the files that decide hook behaviour. Runtime evidence is bound to it."""
    files = sorted((root / BASE).glob("*.py")) + [root / ".claude/settings.json", root / "tests/harness/live_smoke.py"]
    return digest([fingerprint(root, path.relative_to(root).as_posix()) for path in files])


def ecc_version():
    config = Path(os.getenv("CLAUDE_CONFIG_DIR") or Path.home() / ".claude")
    try:
        plugins = json.loads((config / "plugins/installed_plugins.json").read_text())["plugins"]
        enabled = json.loads((config / "settings.json").read_text()).get("enabledPlugins", {})
    except (OSError, ValueError, KeyError):
        return None
    versions = sorted(entry.get("version") or "" for key, entries in plugins.items()
                      if key.startswith("ecc@") and enabled.get(key) for entry in entries)
    return versions[-1] if versions else None


def install_status(names, category):
    config = Path(os.getenv("CLAUDE_CONFIG_DIR") or Path.home() / ".claude")
    try:
        plugins = json.loads((config / "plugins/installed_plugins.json").read_text())["plugins"]
        enabled = json.loads((config / "settings.json").read_text()).get("enabledPlugins", {})
    except (OSError, ValueError, KeyError):
        return [], names
    available = []
    for name in names:
        plugin, short = name.split(":", 1)
        for key, entries in plugins.items():
            if not key.startswith(plugin + "@") or not enabled.get(key):
                continue
            for entry in entries:
                item = Path(entry["installPath"]) / category
                path = item / (short + ".md") if category == "agents" else item / short / "SKILL.md"
                if path.is_file():
                    available.append(name)
                    break
            else:
                continue
            break
    return available, [name for name in names if name not in available]


def route(config, phase, kind, risk):
    selected = config["phases"][phase]
    names = list(dict.fromkeys([*ROUTES.get(kind, ()), *selected["skills"]]))
    if risk in {"READ_ONLY", "LOW"}:
        names = []
    agent_names = selected["agents"] if risk == "HIGH" else []
    if risk == "HIGH" and kind == "build":
        agent_names = ["ecc:java-build-resolver", *agent_names]
    if risk == "HIGH" and kind == "security":
        agent_names = ["ecc:security-reviewer", *agent_names]
    if risk == "HIGH" and kind == "database":
        agent_names = ["ecc:database-reviewer", *agent_names]
    skills, missing = install_status(names, "skills")
    agents, missing_agents = install_status(agent_names, "agents")
    return {"skills": skills[:2], "agents": agents[:1], "unavailable": missing + missing_agents}
