# TripRush 하네스 운영

현재 제품은 **Phase 0**이다. 기획서 [11절과 14절](../PROJECT_PLAN.md#11-개발-phase와-진입-조건)에 Phase별 범위와 완료 기준이 있다. 앱 소스, Gradle Wrapper, CI와 제품 검증 실행기는 아직 없다. 기본 Java는 25.0.2이고 Java 21.0.10도 설치돼 있다. 후보 Java·Gradle·Boot/Modulith·MySQL 조합의 실행은 [14.2절](../PROJECT_PLAN.md#142-phase-1-진입-전-실행-검증)의 증거로 따로 충족해야 한다.

## 일반 작업

프로젝트 Hook은 Python 3.11 이상과 Git을 사용한다. macOS에서 실행을 검증했다. 기본 실행기의 POSIX 프로세스 종료 규약 때문에 Windows 네이티브 실행은 지원 범위 밖이다. Linux/WSL은 미검증이다.

TripRush 루트에서 Claude Code를 열고 기존처럼 요청한다. 한국어와 영어의 명시적 변경 요청은 작업을 자동 등록하고 다른 표현은 모델이 문맥을 확인한다. Hook 안내에 현재 Phase, 추정 작업 유형·위험, 관련 ECC Skill 후보와 선택적인 독립 검토가 나온다. Skill이 실제로 호출됐는지는 Task 기록의 `calls`에서 확인한다. 계획 모드, 설명 및 리뷰는 직접 쓰기가 차단된다. 실제 변경 경로가 넓어지면 최종 검사 범위가 상승한다. 이어서 하기 요청은 새 Task를 만들지 않고 `resume`을 안내한다. 기획서 2절의 MVP 범위 밖(회원·인증·결제·예약 확정 등) 변경 요청은 자동 등록하지 않는다. 실제 위험도와 게이트는 분류가 아니라 verify 시점의 실제 변경 경로로 다시 정한다.

```sh
python3 .claude/harness/harness.py status
python3 .claude/harness/harness.py status --details
```

| 위험 | 기준 | 실행 증거 |
|---|---|---|
| READ_ONLY | 설명·리뷰·계획 모드 | Task 생성 없이 직접 쓰기 차단. 임의 셸·외부 프로세스의 쓰기는 탐지 범위 안에서만 확인 |
| LOW | 일반 문서 등 낮은 영향의 국소 변경 | 변경 경로의 staged/unstaged diff 및 untracked 파일 whitespace 검사 |
| MEDIUM | 일반 코드, API, 테스트, 빌드 | LOW + unit·integration. 관련 프로젝트 게이트가 준비되어야 통과 |
| HIGH | 인증·가격·DDL·외부 연동·경합·정합성·보호 정책 | MEDIUM + critical. 계약에 해당하는 실 DB/HTTP, 실패·재시도·복구·경합과 자원 반환을 포함 |
| 영역 기반 추가 게이트 | 실제 변경 경로의 영역 | 하네스 영역(`.claude/`, `tests/harness/`, `scripts/verification/`, 정책 문서)은 harness, 하네스 코드·Hook 설정의 HIGH 변경은 harness-runtime 추가. `spikes/phase0/`는 phase0-fixtures. 그 밖의 비문서 경로는 unit·integration(+HIGH critical). Phase 0 설계 문서는 diff + harness |

OS 메타데이터(`.DS_Store`, `Thumbs.db`, `ehthumbs.db`, `desktop.ini`)는 정확한 파일명의 **일반 파일**일 때만 변경 범위·위험도·검증 key에서 제외한다. 같은 이름의 링크·디렉터리와 그 아래 경로, 보호 경로의 다른 파일은 그대로 감지한다. `.gitignore`에도 같은 이름을 두지만 판정은 코드 정책이 결정한다.

### Phase-aware 검증 게이트

`python3 .claude/harness/harness.py gates`가 현재 Phase 기준으로 각 게이트를 `READY`, `UNCONFIGURED`(지금 필요하지만 미구성), `NOT_APPLICABLE_IN_PHASE`(이후 Phase 완료 게이트)로 보여 준다. 미구성 게이트는 통과로 보지 않는다.

| 게이트 | 종류 · 대상 | 성공 조건 / 실패 처리 |
|---|---|---|
| diff | 내장 · 변경 경로 | staged/unstaged/untracked whitespace·충돌 표식 0 |
| harness | 내장 · `tests/harness` | 실행 테스트 1건 이상, 실패·Skip 0 |
| harness-runtime | 내장 · `runtime_cases`의 실세션 smoke 기록 | 모든 필수 case가 PASS이고 현재 `claude --version`, 활성 ECC 버전, Hook 동작 파일 digest와 일치하며 30일 이내. 누락·실패·버전 불일치·만료는 FAIL과 재실행할 smoke 목록, CLI 없음은 UNAVAILABLE |
| phase0-design | 내장 · `phase0_design` 요구사항 | 기획서 12절 상세 문서 9종(최소 분량, TODO/TBD 없음), 상태·맥락·결정·결과가 있는 ADR과 Accepted ADR, `docs/experiments/phase0/validation.json`의 14.2절 8개 항목(VALIDATED 또는 ADR이 있는 VALIDATED_WITH_LIMITS, 명령, 종료 코드 0, 환경, 증거 파일), 의존성 항목의 해석 버전·ADR, 사람 검토 기록. JUnit 증거는 테스트 1건 이상·실패/Skip 0. 문서 내용의 타당성은 사람이 검토한다 |
| phase0-fixtures | 앱 스크립트 · `spikes/phase0/` 실행 fixture | 등록된 `scripts/verification/phase0-fixtures`가 JUnit 1건 이상, 실패·Skip 0. 미등록은 UNCONFIGURED |
| unit · integration · critical | 앱 스크립트 · 애플리케이션 코드 | 등록된 스크립트의 JUnit 결과 기준. 미등록은 UNCONFIGURED |
| phase1-baseline 이후 | 앱 스크립트 · 각 Phase 완료 | 해당 Phase 전까지 NOT_APPLICABLE_IN_PHASE |

Phase 0 완료(`verify <Task> --phase-gates` → `phase-complete <Task>`)에는 harness, harness-runtime, phase0-fixtures, phase0-design이 모두 PASS여야 한다. `phase-check`는 같은 게이트를 읽기 전용으로 실행하고 Phase 기록을 남기지 않는다. 검증 기반 자체를 만드는 작업의 순환 의존은 다음 순서로 푼다. 기술 검증 fixture와 실행 스크립트를 같은 Task에서 만들고, 사용자가 `scripts/verification/<gate>`와 `application_gates` 등록 범위를 approve하면 그 Task의 verify가 새 게이트를 실제로 실행한다. 테스트가 없거나 Skip이면 통과하지 않는다.

게이트 명령은 보호된 레지스트리에 등록된 이름으로만 실행한다. 실행기는 고정 argv로 호출하고 테스트 결과를 **새로 생성한** `TRIPRUSH_JUNIT_DIR`에 JUnit XML로 써야 한다. 결과 수, 실패·Skip과 종료 코드를 확인한다. 실험 게이트는 계획서의 환경·버전·원시 자료를 보존하고 해당 계약을 검사하는 케이스를 내야 한다.

마지막 편집 후 Claude가 `verify <Task ID>`와 `finish <Task ID>`를 실행한다. 앱 게이트 또는 외부 의존성이 없으면 `suspend <Task ID>`로 남긴다. `verify --risk HIGH <Task ID>`로 추가 검증이 요구될 때 위험을 올릴 수 있다. `verify <Task ID> --phase-gates`와 `phase-complete <Task ID>`는 제품 Phase 전환 시 기획서 전체 완료 조건을 검토한 후 사용한다. 관련 단계 및 이전 회귀 게이트를 모두 확인하고 필수 자료는 사람이 검토한다. Task의 완료와 Phase 완료 기록은 별개다.

### 보호 경로 변경 승인

보호 경로는 기본적으로 직접 쓰기와 완료가 모두 차단된다. 사용자가 범위를 승인한 Task만 예외다. 사용자는 Claude 세션 밖의 **자기 터미널**에서 `python3 .claude/harness/harness.py approve <Task ID> --path <경로>`를 실행하고 Task ID를 다시 입력한다. 디렉터리는 `/`로 끝나게 적는다. `.git/`, 상태 DB, 프로젝트 밖·`..`·절대 경로는 승인할 수 없다. Claude 세션(`CLAUDECODE`, `TRIPRUSH_SESSION`)이나 터미널이 아닌 입력에서는 거부한다. 승인 뒤에도 링크를 통한 쓰기, 승인 범위 밖 보호 경로 변경은 차단되고 verify가 실패한다. 같은 OS 사용자의 의도적 위조는 막지 못하므로 승인 범위·검증 결과는 사람이 확인한다.

## Claude 턴 종료 후 Codex 리뷰

TripRush에서 변경 요청을 제출하면 Claude Code가 실행하기 전 파일 상태를 저장한다. 메인 Claude의 `Stop`에서 프로젝트 하네스가 응답 종료를 허용하고 실행 중인 백그라운드 작업이 없을 때, 그 턴의 파일 변경을 고정해 `codex exec`를 읽기 전용으로 한 번 실행한다. Git 커밋 유무와 무관하게 추적 파일과 Git이 무시하지 않는 새 파일을 비교한다. 질문·계획 모드, 파일 변화가 없는 턴, 중단 및 API 실패는 리뷰를 실행하지 않는다.

완료된 Task의 변경은 같은 Claude 응답에서 최대 120초 동안 Codex 리뷰를 기다린다. Claude는 해당 턴의 리뷰를 읽고 원래 요청 범위에서 타당한 지적만 후속 Task로 수정한 뒤 기존 검증과 완료 절차를 실행한다. 턴당 리뷰 호출은 한 번이다. 미완료 Task의 리뷰는 기존처럼 백그라운드에 저장한다. 대기 시간이 지나면 Claude가 미반영 상태를 보고한다. 최신 완료 결과는 [.claude/harness/state/codex-review/latest.md](../.claude/harness/state/codex-review/latest.md)에 있다. 턴별 디렉터리에서 `turn.patch`, `review.md`, `codex.log`를 볼 수 있다. 큰 파일과 바이너리는 변경 사실을 기록한다. 같은 워크트리에서 사용자나 다른 프로세스가 동시에 수정하면 그 변경도 턴 비교에 들어갈 수 있다.

Claude가 실행되는 환경에 로그인된 `codex`가 `PATH`에 있으면 별도 실행 명령 없이 동작한다. 특정 Claude 실행에서 끄려면 `TRIPRUSH_CODEX_REVIEW=0 claude`로 시작한다.

## 실행 계약

| Trigger · 실행 주체 | 입력 → 출력 · 상태와 증거 | 수준 · 실패 및 복구 |
|---|---|---|
| SessionStart · 프로젝트 Hook, 4초 | 세션 ID와 startup/resume/compact → 현재 Phase, 미완료 작업 ID. Bash에 작업 소유자용 세션 ID 전달 | **ENFORCED** 상태 조회와 저장, **GUIDED** 작업 선택. 세션 시작 실패 시 로컬 `status` 확인 |
| UserPromptSubmit · 프로젝트 Hook, 5초 | 프롬프트를 메모리에서 분류 → Task ID/Phase/후보, 직전 턴의 작업 연결. 프롬프트 원문은 저장되지 않음 | 작업 소유권 **ENFORCED**, 자연어 분류·실제 Skill/Agent 선택 **GUIDED**. 애매하면 `start --kind …` 또는 `resume …`. 선택 실패 시 기획서와 고정 검사 사용 |
| PreToolUse · 기존 ECC + 프로젝트 Hook, 4초 | 직접 쓰기 대상의 원래 경로와 해석된 경로 → 보호/읽기 전용/다른 작업의 쓰기 거부 | 내장 쓰기 도구의 일치 경로 **ENFORCED**. 셸·별도 프로세스는 기존 ECC 안전 정책에 의존하며, 변경 뒤 fingerprint로 감지한 보호 경로는 완료 불가 |
| PostToolUse / Failure · ECC 및 프로젝트 Hook, 4초 | ECC 관찰은 기존 Hook 사용. TripRush는 성공/실패한 ECC Skill·Agent 이름을 Task별 최대 12개 기록 | **ENFORCED** 등록 도구의 관찰. 호출 후보와 도구 응답 성공을 별도 기록. 일반 도구의 원문 결과·인자 기록은 프로젝트가 하지 않음 |
| verify / finish · 프로젝트 CLI | 변경 전후 파일 fingerprint·실행 환경·고정 gate·종료 코드·테스트 수·Skip·경과 시간 → SQLite 증거 | **ENFORCED** Task/Phase 완료 기록. diff 프로세스당 5초, 하네스 60초, 제품 게이트당 180초. 프로젝트가 자동 재시도하는 검증은 0회. 명령 중단 시 Gate가 다시 필요하고 상태는 유지 |
| Stop · 프로젝트 Hook, 최대 135초 | 턴별 한 번 상태 평가. 완료 증거 없이 응답 종료 시 한 번 추가 작업 요청 → 재진입에서 BLOCKED | **ENFORCED** Hook 출력과 로컬 상태, **GUIDED** 모델의 재검증·보고. CLI/API가 강제 종료되면 운영자가 상태를 읽고 재개 |
| StopFailure / SessionEnd · 프로젝트 Hook, 4초 | 미완료 소유 작업을 BLOCKED로 저장하고 그 Task의 예약을 유지한 채 세션 소유만 해제 | **ENFORCED** 이벤트 수신 시 상태 전이. 훅 미발생 중단은 로컬 운영자 복구 이용 |
| Task 완료 · 로컬 트랜잭션 | 중복 제거된 관찰·검증 키 → NO_CHANGE, 후보 또는 안내 승격. 다음 Task에 제한해 안내 주입 | 구조화된 안내에 한해 **ENFORCED**. 자유 형식 학습, 외부 추가 조사, 정책 수정은 **GUIDED** 또는 **MANUAL**. 저장 실패 시 SQLite 전체 트랜잭션 롤백 |
| Phase 종료 · Phase 게이트 및 운영자 | 누적 Task 시간·검증·실제 호출 요약 및 기획서 Phase 산출물 | 상태·선행 검증 **ENFORCED**, 범위 축소·중복 규칙 통합·연구 갱신 **GUIDED**. 정책 파일 적용은 **MANUAL** |

등록된 Hook은 트리거 단위로 실행되고 데이터는 로컬 워크트리 기준으로 처리한다. 제품 테스트는 `verify` 호출에 한해 실행된다. Hook이 모델에게 보낸 진행 안내를 모델이 이행하거나, 비정상적인 세션에서 Hook이 반드시 실행된다는 보장은 없다. ECC GateGuard는 자체 맥락·권한 판단을 유지한다. 여러 명령을 한 셸 호출로 묶는 대신 안내된 검증 명령을 각각 실행한다.

## 피드백, 버전과 복구

- 일반 개발 작업은 검증 완료 시 자동으로 NO_CHANGE 또는 후보를 기록한다. 그 뒤 장기적 사용자 피드백이 들어오면 모델은 `feedback <Task ID> --signal <분류>`를 이전 Task에 연결한다. 분류는 `workflow-correction`, `security-risk`, `data-integrity`, `regression`, `obsolete-hint`다. 자유 문장, 사용자의 발언 원문, 도구 응답 원문은 저장하지 않는다.
- 자동 적용 범위는 `stale-evidence`라는 코드 소유 템플릿 한 개다. 실제 검증 통과 → 변경으로 증거 무효 → 새 검증 성공을 **다른 Task 두 개**에서 나타낸 경우에만 고려한다. 검증에 사용한 fingerprint와 검증기 버전(보호 파일 내용 및 Python)으로 묶는다. 검증·승격은 동일 SQLite 트랜잭션에서 처리하고 같은 작업 유형의 후속 변경 Task Hook에서 활성화한다. 후보 데이터로 새 명령·파일 경로·프롬프트를 실행할 수 없다.
- 사용자가 보고한 독립적인 보통 이슈 두 건은 제안, 중대한 보안·정합성·회귀는 한 건부터 승인 대기로 간다. 파일 변경, ECC Instinct/Skill 승격, 보호 규칙 및 품질 게이트 변경은 사용자가 범위와 기준 버전을 승인한 후 독립 검증하는 수동 작업이다.
- 30일 만료, 검증기 버전 변경 또는 활성 안내 이후 재발 두 건은 자동 안내를 중단한다. 반영 전후 확인은 후속 Task별 실제 검사 수와 재발 여부를 비교한다. 인과 효과나 토큰 절감 수치는 표본 없이 확정하지 않는다.
- `python3 .claude/harness/harness.py rollback-hint stale-evidence --revision <번호>`는 정확한 활성 리비전만 철회한다. 사용자 코드와 설정은 남는다.
- 세션 재시작은 `claude --resume <세션 ID>` 또는 같은 Task에 대한 `resume <Task ID>`를 사용한다. 정상 종료 이벤트가 없었다면 Claude 밖에서 기존 세션이 종료됐음을 확인하고 `recover <Task ID> --owner <이전 세션 ID>` 후 `resume`을 사용한다. 명시적으로 포기한 경우 `cancel <Task ID>`로 작업 상태만 종료한다. 기존 변경을 자동 되돌리는 명령은 없다.
- 같은 워크트리에 변경 Task 하나만 할당한다. 읽기 세션은 그 작업의 변경을 자기 변경으로 합산하지 않는다. 병렬 변경 작업은 각각의 워크트리에서 실행한다. SQLite의 쓰기 트랜잭션은 짧게 유지하고 실제 제품 테스트는 트랜잭션 밖에서 실행한다.
- 중지할 때 프로젝트의 `.claude/settings.json`에서 해당 프로젝트 dispatcher 등록만 별도 승인 변경으로 제거하고 새 세션에서 확인한다. 상태 DB가 손상되면 Claude 세션을 닫고 `.claude/harness/state/`를 보존 이름으로 옮긴 뒤 재개한다. 기존 증거는 복구되기 전까지 재사용하지 않는다.

## 보호 경계와 비용

`CLAUDE.md`, `AGENTS.md`, 기획서와 이 운영 정책, `.gitignore`, `.claude/`, `.github/`, `tests/harness/`, `scripts/verification/`, 로컬 MCP·환경설정은 보호 대상으로 판정한다. 사용자와 같은 OS 권한으로 열린 셸·임의 MCP·별도 프로세스의 파일 쓰기, 같은 사용자가 DB와 검증기 자체를 바꾸는 행위, 검사 중 변경 후 원복되는 외부 쓰기는 여기서 완전히 제한할 수 없다. 자동 개선의 쓰기 범위는 고정된 SQLite 안내 행에 한정한다. 현재 브랜치 보호와 독립 CI 게이트는 구성돼 있지 않다. 제품 기반이 생기는 단계에서 검토한다.

검증 fingerprint는 Git의 추적·비무시 미추적 경로와 고정 로컬 설정의 내용/실행 비트, 선택 실행기 버전과 주요 Java 환경을 묶는다. 같은 명령을 실행하는 동안 소스가 바뀌면 검증이 실패한다. Git ignore 아래에 뒤늦게 들어간 일반 파일, 관리되지 않는 외부 호스트/이미지 환경은 별도 증거가 필요하다. 변경 전 증거가 없다면 사전 실패 여부를 추측하지 않는다.

SQLite 파일은 `.claude/harness/state/`에서 로컬 권한으로 보관하고 Git에서 제외한다. 최근 Task 96건, 세션 24건, 학습 키 16개 및 90일 이력을 기준으로 정리한다. 활성 작업과 Phase 근거는 보존한다. 제품 검사별 결과와 최대 64KiB 출력의 fingerprint를 보관한다. 변경이 있는 턴마다 Codex 리뷰 호출 1회가 발생한다. Task별 자동 토큰·사용자 개입률·회귀율·장기 개선 효과는 프로젝트가 직접 수집하지 않는다.

## 환경 확인

| 기능 | Codex 구축 환경 | Claude Code 실행 환경 |
|---|---|---|
| OS/CLI/파일 | macOS 26.6.2 arm64, Codex 0.174.0, 파일·명령 접근 ENABLED | 같은 macOS. bootstrap은 Claude Code 2.1.339, 2026-12-11 재검증은 2.1.345 기준. 실세션 증거는 버전별로 `harness-runtime`이 판정 |
| 런타임/도구 | Python 3.15.2, SQLite 3.54.1, Node 24.22.1, Docker 29.5.2 및 Compose 5.1.3 AVAILABLE | Python Hook과 Git 실행 ENABLED. 기본 Java 25.0.2와 설치된 21.0.10은 AVAILABLE. 제품 Wrapper·테스트는 UNAVAILABLE |
| 플러그인/Skills/Agents | Codex ECC 2.2.3, 별도 웹 도구와 MCP 및 Skills AVAILABLE | 실세션 init에서 ECC 2.2.3, Vercel, Jobstack, Orca 및 클라이언트 번들 표시. 실제 ECC TDD Skill 호출 확인. Agent는 목록과 라우팅 후보 확인, 이 bootstrap에서는 호출하지 않음 |
| 글로벌/프로젝트 Hook | 기존 설정 조사, 프로젝트 스크립트 테스트 | 기존 사용자/클라이언트·ECC Hook과 프로젝트 Hook ENABLED. 사용자 설정과 플러그인 설치는 그대로 사용 |
| ECC 연속 학습 | 설치본 분석 AVAILABLE | 도구 관찰과 관찰 파일 생성 ENABLED. 백그라운드 observer 기본 `enabled:false` DISABLED. Instinct 상태·승격 명령 AVAILABLE, 자동 생성·장기 재사용 UNVERIFIED |
| Auto Memory | Claude의 기능이라 Codex 실행에는 UNAVAILABLE | 실세션 init의 `memory_paths.auto`와 전역 기본값 확인. TripRush에서 메모리 쓰기·다음 Task 반영 UNVERIFIED |
| 조사/MCP | ego-browser 2.2.1 실브라우저와 Codex Web 사용 ENABLED | ego-browser CLI 설치 AVAILABLE, Claude의 실제 브라우저 호출 UNVERIFIED. CLI의 Claude Docs/Chrome DevTools/AWS MCP 상태 연결 확인, Vercel MCP 인증 필요. 격리 smoke는 MCP 연결을 제외 |
| 조합 검증 | 단위·통합·합성 Hook 검증 | Claude 프로세스와 프로젝트 Hook 실세션 별도 검증. 프로젝트별 사용 가능 여부는 `/hooks`, `/context`, `/mcp`에서 확인 가능 |

[조사와 설계 추적](research/harness-findings.md)에서 외부 근거, 적용 판단과 프로젝트 기획서 변경 지점을 확인할 수 있다.

## 검증과 Bootstrap 상태

```sh
python3 -m py_compile .claude/harness/*.py tests/harness/*.py
python3 -m json.tool .claude/settings.json
python3 -m json.tool .claude/harness/phases.json
python3 -m unittest discover -s tests/harness -b
python3 tests/harness/live_smoke.py codex-review
python3 tests/harness/live_smoke.py docs
python3 tests/harness/live_smoke.py agent
python3 tests/harness/live_smoke.py skill-resume
python3 tests/harness/live_smoke.py protection
python3 tests/harness/live_smoke.py compaction
python3 tests/harness/live_smoke.py evolution
```

정적 Python·JSON 검증과 단위·통합·합성 테스트 34건이 통과했다. 내장 harness gate 결과는 종료 코드 0, Skip 0건, 4.589초였다. 아래 실세션 smoke 5건도 모두 통과했다. 실세션 smoke는 합성 문서만 있는 임시 Git 저장소를 만들고 실제 Claude CLI로 호출한다. 사용자 플러그인은 기본 로딩하되 MCP는 제외하고 테스트별 파일·운영 명령만 세션 단위로 허용한다. 검증 중 Claude의 실제 요청 비용 및 모델 응답으로 인한 재시도가 생길 수 있다. 일반 개발에는 smoke를 자동 실행하지 않는다.

| 시나리오 | 확인한 검증 수준 | 남은 검증 |
|---|---|---|
| 1–11 · 작업, Phase, 라우팅과 위험 | STATIC, UNIT, INTEGRATION, 합성 이벤트, LIVE_E2E. 일반 README 변경, LOW diff-only, 실제 ECC Skill 성공, 필수 앱 검사 없는 MEDIUM 차단, 합성 HIGH 승격 | 실제 제품의 구조·MySQL·HTTP·회귀 게이트, 선택적 Agent 호출 |
| 12–22 · 피드백과 발전 | 합성 독립 Task에서 NO_CHANGE·단일 사례·두 사례 승격·승인 대기·버전 변경 정리. 최신 안내의 후속 Claude Runtime 주입은 LIVE_E2E | 비합성 작업에서의 장기 사용자 피드백·비용·재발률 비교, ECC Instinct 승격과 장기 재사용 |
| 23–35 · 보호와 실패 | 직접 보호 경로 쓰기 거부 LIVE_E2E. 보호 경로 간접 변경 감지, 외부 도구 원문 미저장, 재진입, timeout, 실패 후 롤백, stale 증거 거부, 비인가 경로, Git ignore와 중복 Hook 설정은 합성 검증 | 동일 OS 권한을 가진 임의 프로세스 쓰기와 모든 MCP 전송 경로 독립 차단, 실제 외부 콘텐츠 전체에 대한 모델 행동 |
| 36–42 · 활성화와 복원 | SessionStart·라이브 다음 Task 활성화·CLI 재시작과 `/compact` LIVE_E2E. 동시 CLI 프로세스 예약 충돌과 비정상 종료 SQLite 롤백은 INTEGRATION | 인터랙티브 사용자의 물리 인터럽트로 인한 모든 복구 경로 |
| 43–48 · 비용 | LOW 작업의 gate 경량화 LIVE_E2E. Skills 후보 수 제한과 추가 LLM 호출 없는 자동 처리, 계획서·연구 자료의 선택 참조 | 유사 실제 Task의 운영 토큰·시간 전후 비교, 장기 개선 효과 |

Bootstrap의 파일 생성과 정적·합성 검증을 완료했고, 합성 저장소의 신규 세션에서 실제 Hook 및 개선안 활성화를 확인했다. 효과는 이전·후속 실제 작업 데이터가 모일 때 평가한다. ECC GateGuard와 권한에 의해 진단 또는 쓰기 호출이 먼저 막히는 경우를 실세션에서 확인했다. 보호 검사는 프로젝트 정책 대상 합성 문서로 옮겨 Hook의 독립적인 거부 증거를 확인했다.

| Bootstrap | 상태 | 근거 |
|---|---|---|
| A · Research & Planning | PASS | 공식 자료와 해당 태그의 구현·테스트를 대조하고 기획서의 근거 경로 및 Phase 증거를 보완했다. 핵심 설계 변경 승인 대기는 없다. 제품 Phase 0에서 검증할 후보는 기획서 14.2절에 남겼다. |
| B · Core Harness | PASS | 새 세션 프로젝트 Hook, 실제 변경 경로와 위험 등급 게이트, ECC 선택 및 실제 호출, 누락 게이트 차단을 확인했다. |
| C · Adaptive Evolution | PASS | NO_CHANGE와 반복 기준, 단일 제한 템플릿 승격, 후속 활성화, 상태 트랜잭션, 버전 불일치·실패 시 롤백을 검증했다. |
| D · Acceptance | PARTIAL | 합성 및 실세션에서 핵심 동작을 확인했다. 앱 테스트 기반이 없어 MEDIUM/HIGH의 실제 제품 통과는 미검증이고, 장기 효과와 독립 CI 보호는 운영 증거가 없다. 제품 Phase 0 완료 증거는 여전히 대기 중이다. |

### 2026-12-11 Runtime 인수와 결함 수정

Claude Code 2.1.345, ECC 2.2.3, Python 3.15.2(macOS)에서 재검증했다. `live_smoke.py`는 결과와 버전을 상태 DB의 `runtime` 행에 기록하고, `harness-runtime` 게이트는 이 기록만 증거로 쓴다.

| 결함 | 조치 | 증거 |
|---|---|---|
| D1 `.DS_Store`가 문서 Task를 MEDIUM으로 올림 | 정확한 이름의 일반 파일만 범위·key에서 제외, `.gitignore` 보완 | 회귀 테스트: README, README+메타데이터, ADR+메타데이터, 앱 파일, 보호 파일, 링크·디렉터리 위장 |
| D2 Phase 0 완료 게이트 미구현 | `harness-runtime`, `phase0-design` 내장 게이트와 `phase0-fixtures` 완료 게이트 | 산출물 없는 상태 FAIL, 위조·불완전 증거 FAIL, 충족 fixture에서 Phase 0→1 전이 |
| D3 앱 게이트 부재로 개발 차단·순환 | 변경 영역 기반 게이트, 보호 경로 `approve` 절차, `gates`·`phase-check` | 영역별 게이트 표, 승인 범위 밖·링크 쓰기 거부, 비터미널·Claude 세션 승인 거부 |
| D4 설계·재개·범위 밖 요청 오분류 | 의도·서술어 위치·범위 메모 기반 분류, 실제 경로로 재판정 | 한국어·영어 19문장, 자동 등록 금지 사례, 범위 확대 시 HIGH 상향 |
| D5 프로젝트 밖 쓰기 거부 | DEFER. 차단 유지, 이유 메시지 명확화 | Hook 입력에 scratchpad를 결정적으로 식별할 값이 없음 |
| D6 Runtime 증거 버전 | 아래 smoke 재실행 | `docs`, `agent`, `skill-resume`, `protection`, `compaction`, `evolution`, `codex-review` 모두 exit 0 |

변경 전 36건, 변경 후 52건(실패·Skip 0)이 통과했다. 새 회귀 테스트 10건 중 9건은 변경 전 코드에서 실패해 결함을 재현했다. 적용 직후 verify에서 이전 코드가 기록한 baseline의 `.DS_Store`가 삭제로 보여 앱 게이트가 요구되는 이전 호환 결함을 발견했다. 양쪽이 일반 파일·부재인 메타데이터 이름만 변경에서 제외하도록 고치고 회귀 테스트를 추가했다. 실세션에서 Agent 호출 기록, Stop 1회 차단 후 재진입 해제(`stop_limit`), `/compact` 뒤 같은 Task 유지와 SessionEnd 해제를 확인했다.

D7(2026-12-12 수정): Claude Code는 백그라운드 작업 결과를 `<task-notification>` 블록 하나로 된 queued command로 전달하고, 이것이 UserPromptSubmit으로 들어와 읽기 요청으로 분류됐다. 세션이 `read`가 되어 자기 Task의 verify·finish·suspend가 거부됐다. 이제 프롬프트 전체가 알림 블록 하나이면 세션 모드·Task 연결·baseline·턴과 Codex 리뷰 스냅샷을 유지하고 상태를 쓰지 않는다. 직접 입력해도 기존 모드가 유지될 뿐 권한이 늘지 않으며, 알림 뒤에 사용자 문장이 붙으면 평소처럼 분류한다. 회귀 테스트 2건(수정 전 실패), 54건 통과, 2.1.345 실세션에서 백그라운드 smoke 완료 알림 뒤 `change` 모드와 Task 유지를 확인했다.
