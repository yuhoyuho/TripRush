# AI 코드 리뷰 기록

TripRush는 Claude Code가 구현하고, 변경이 있는 턴이 끝날 때마다 Codex가 그 턴의 diff를 읽기 전용으로 리뷰한다([하네스 운영 문서](HARNESS.md#claude-턴-종료-후-codex-리뷰)). 리뷰 원문은 로컬 상태 디렉터리(`.claude/harness/state/codex-review/<턴>/review.md`, Git 제외)에 남는다. 이 문서는 그 원문을 Phase별로 요약하고, 각 지적이 어떻게 처리됐는지를 **현재 코드에서 다시 확인한 결과**로 적는다.

- 확인일: 2026-12-22, 기준 커밋 `cd003ef`
- 처리 상태: **반영**(코드·테스트·문서에서 확인), **부분 반영**, **미해결**(후속 과제)
- 별도로 Phase 4에서는 ECC `java-reviewer` 에이전트 독립 리뷰를 한 번 실행했다([RESILIENCE_POLICY](RESILIENCE_POLICY.md) "Phase 4 결과").

## 요약

| 리뷰 턴 | 날짜 | 범위 | 지적 | 반영 | 부분 | 미해결 |
|---|---|---|---|---|---|---|
| `775a2e1f…-12` | 2026-12-11 | Phase 0 하네스 정책 | 2 | 2 | 0 | 0 |
| `ce9d72c2…-2` | 2026-12-12 | Phase 0 JUnit 증거 경로 치환 | 1 | 1 | 0 | 0 |
| `351a725b…-2` | 2026-12-12 | Phase 1 시작(DB·모듈 골격) | 3 | 3 | 0 | 0 |
| `7d144059…-1` | 2026-12-13 | Phase 3 캐시 실험 | 5 | 5 | 0 | 0 |
| `ce0aa9be…-4` | 2026-12-15 | Phase 4 시한 절단·서킷 표본 | 4 | 4 | 0 | 0 |
| `f4ce6598…-1` | 2026-12-16 | Phase 5 성능 러너·증거 | 5 | 3 | 2 | 0 |
| `4a9a941f…-2` | 2026-12-19 | Phase 6 재현 러너·증거 | 4 | 4 | 0 | 0 |
| `4a9a941f…-7` | 2026-12-22 | 미해결 4건 수정 | 2 | 2 | 0 | 0 |
| **합계** | | | **26** | **24** | **2** | **0** |

## Phase별 상세

### Phase 0 — 하네스 정책 (`775a2e1f…-12`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| 검증 공백 | `policy.py` 변경 뒤 smoke 증거가 다시 만들어졌는지 확인 필요 | **반영** — `harness-runtime` 게이트가 해시가 다른 증거를 `stale_version`으로 거부한다. smoke 재실행 기록은 [HARNESS](HARNESS.md) D6 |
| 기존 결함 | 백그라운드 완료 알림이 읽기 요청으로 분류돼 활성 Task의 verify/finish가 막힘(D7) | **반영** — 알림 단독 프롬프트는 세션 모드를 유지(HARNESS D7, 회귀 테스트 2건) |

### Phase 0 — JUnit 증거 익명화 (`ce9d72c2…-2`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P3 | JUnit XML에 로컬 사용자명이 남음 | **반영** — 커밋 `6a982bc`(사용자명 마스킹) |

### Phase 1 — DB·모듈 골격 (`351a725b…-2`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P1 | JDBC 세션 UTC 보장 누락(ADR-0003) | **반영** — `application.properties`의 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`, 실제 MySQL 왕복 테스트 |
| P2 | MySQL 통합 테스트 없음(Flyway·제약·UTC) | **반영** — `StaySchemaContractTest` 등 Testcontainers MySQL 테스트(`integration` 게이트) |
| P2 | 모듈 허용 목록·`offer` 헥사고날 규칙 회귀 검증 없음 | **반영** — `ModularityTest`, `ArchitectureRulesTest`(커밋 `204c1db`) |

### Phase 3 — 캐시 실험 (`7d144059…-1`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P1 | `cache-evidence` 태그가 unit에서 빠지지 않아 unit 게이트 실패 | **반영** — `scripts/verification/unit`의 제외 태그 |
| P1 | `phase3-cache` 게이트 실행기 없음 | **반영** — `scripts/verification/phase3-cache`, `phases.json` 등록 |
| P2 | k6 시작 기준 카운터 수집으로 측정 경계가 어긋남 | **반영** — 측정 시작(60s) 스냅샷부터 증분([phase3 README](experiments/phase3/README.md)) |
| P2 | INSERT와 `last_insert_id()`를 별도 JDBC 호출로 실행해, 다른 풀 연결을 받으면 틀린 ID | **반영** — 삽입한 문장에서 생성 키를 받는 `GeneratedId.insert`(`GeneratedKeyHolder`)로 교체. 지적된 2곳과 같은 방식을 쓰던 3곳 모두 |
| P2 | 만료 실험 지연을 "공통 시작 게이트부터"로 기록했지만 코드는 각 스레드가 깨어난 뒤부터 잰다 | **반영** — `ConcurrentCalls`가 게이트를 연 공통 시각부터 잰다. 회귀 테스트 `ConcurrentCallsTest`, `expiration.json` 재측정([phase3 README](experiments/phase3/README.md)) |

### Phase 4 — 시한 절단과 서킷 표본 (`ce0aa9be…-4`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P1 | HTTP 미전송 예산 소진도 느린 성공 표본으로 집계될 수 있음 | **반영** — `FailureKind.BUDGET_EXHAUSTED`/`DEADLINE_CUT` 분리, 미전송은 표본 제외(커밋 `2d5b6fc`) |
| P2 | 정확히 400ms가 Resilience4j(`>`)와 다르게 집계됨 | **반영** — 느린 표본 경계를 400ms 초과로 통일 |
| P2 | 임대·응답 제한 교차 조건 회귀 없음 | **반영** — `POOL_TIMEOUT`/`TIMEOUT` 유지와 `deadline_cut` 미증가 테스트 |
| P2 | 정책 문서가 자원 회수 시점을 잘못 보장 | **반영** — [RESILIENCE_POLICY](RESILIENCE_POLICY.md) "알려진 한계"에 전체 호출 시간 상한이 없음을 명시 |

### Phase 5 — 성능 러너와 증거 (`f4ce6598…-1`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| 높음 | 장애 실험은 `FAULT=recovery`인데, k6의 요청 단위 "장애 중 가격·확인 금지" 검사는 `failure`일 때만 동작 | **부분 반영** — 증거 테스트가 실행 단위로 `CONFIRMED ≤ 제휴사 성공 호출`과 장애 구간 비율을 대조한다. 요청 단위 k6 검사는 여전히 `recovery`에서 꺼져 있다(`perf/k6/phase5.js:146,178`). 후속: 장애 시각표를 k6에 넘겨 구간별로 검사 |
| 높음 | 자원 표본이 하나도 없으면 포화 신호가 빈 배열이 되어 안정 단계로 오판 | **반영** — 표본 0이면 `no_samples`(불안정), 단계별 표본이 기대치의 80% 미만이면 실행 무효. 기록된 실행은 모두 기준을 만족. 회귀 테스트 `perf/test_measurement.py` |
| 중간 | 장애 주입 시각을 WireMock 호출 **전**에 기록 | **반영** — 호출 완료 시각(`at`)과 소요 시간(`call_ms`)을 기록하고 지연 한도도 완료 시각으로 판정. 같은 코드를 쓰던 Phase 2·4 러너도 수정. 회귀 테스트 `perf/test_measurement.py` |
| 중간 | Prometheus `up` 표본이 하나만 있어도 통과 | **부분 반영** — 표본 수(`up_points`)는 기록하지만 증거 테스트는 `up_all_1`만 확인한다 |
| 중간 | 복구 판정에서 최초 OPEN을 필수로 보지 않음 | **반영** — 증거 테스트가 연산별 `CLOSED→OPEN` 전이 2회 이상(최초 장애 + 재장애)을 요구 |

### Phase 6 — 재현 러너와 증거 (`4a9a941f…-2`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P1 | Phase 6 파일이 커밋된 뒤 재현하면 러너의 코드 입력에는 포함되고 증거 테스트는 제외해 항상 불일치 | **반영** — `code_inputs()`도 `PHASE6_FILES`를 제외하고, 증거 테스트가 기록에 Phase 6 파일이 없음을 확인. Phase 6 파일을 담은 커밋 `ec61ff2`를 실제로 다시 재현해 통과 |
| P1 | `unit`이 `reproduction-evidence`를 실행해, 새 커밋의 클론에서 이전 증거로 실패(새 증거를 만들 수 없는 순환) | **반영** — `scripts/verification/unit` 제외 태그에 추가(보호 경로 승인), `phase6-reproduction`에서만 실행. 재현 클론의 unit은 94건으로 통과 |
| P2 | 진단 실행이 기록된 JUnit·성능 증거를 덮어씀 | **반영** — `--skip-gates`/`--skip-perf`는 `build/phase6-diagnostic/`에만 씀 |
| P2 | 러너 SHA-256을 기록만 하고 검증하지 않음 | **반영** — 증거 테스트가 현재 `perf/reproduction.py`와 `runner.sha256`을 비교. 수정 직후 이전 증거가 실제로 실패함을 확인한 뒤 다시 재현 |

### Phase 6 — 미해결 4건 수정 (`4a9a941f…-7`)

| 심각도 | 지적 | 처리 |
|---|---|---|
| P1 | 자원 표본이 0인 `spike` 무효 실행을 집계하면 `KeyError`로 `results.json` 생성이 멈춤 | **반영** — 무효 실행은 판정하지 않고 `not_judged`에 이유를 기록. 테스트로 `KeyError`를 재현한 뒤 수정 |
| P2 | 표본이 부족해 무효인 `stress` 실행이 안정 판정과 구분되지 않음 | **반영** — 같은 `not_judged` 처리. 60초 단계의 표본 23개·24개를 집계 결과까지 확인. 기록된 Phase 5 판정은 그대로임도 테스트 |

## Phase 6에서의 처리

- Phase 6 완료 때 남아 있던 미해결 4건은 모두 **측정·테스트 도구**에 대한 지적이었다. 2026-12-22에 고쳤고, 고친 커밋을 새 환경에서 다시 재현했다([재현 기록](experiments/phase6/README.md)).
- Phase 2·4·5의 부하 실행 기록은 다시 만들지 않았다. 장애 시각은 호출 직전 기준으로 남아 있으며, 이 차이는 각 기록에서 WireMock 호출 한 번의 소요 시간이다(재현 실행에서 16–61ms).
- 부분 반영 2건(k6 요청 단위 검사, Prometheus `up` 표본 수)은 후속 과제로 남긴다.
- Phase 6 자체의 변경(재현 러너, 증거 테스트, 문서)도 Codex가 리뷰했다. 지적 4건은 모두 Phase 6 범위라 후속 커밋에서 고쳤다(위 표).
