# Resilience Policy

시간 예산·타임아웃·서킷·Bulkhead·복구 정책의 실행 기준이다. 근거는 PROJECT_PLAN 6절·8절·9.3절, 확정 근거는 ADR-0002~0004다. 아래 실측값은 Phase 0 스파이크(로컬, linux/arm64 컨테이너)의 값이다.

## 예산

| 구간 | 상세 | 재확인 | 비고 |
|---|---:|---:|---|
| 필수 숙소 조회 | 200ms | 200ms | 재확인은 캐시 우회 |
| 리뷰 | 150ms | 실행 안 함 | |
| 제휴사 | 550ms | 550ms | 실행 대기·풀·연결·읽기·검증 포함 |
| 응답 여유 | 100ms | 100ms | |
| 전체 Deadline | 1,000ms | 850ms | 공통 실험 프로파일은 5초, 제휴사 단계 4초 |

`RequestDeadline`은 진입 시 한 번 만들고 `System.nanoTime()` 차이로 남은 시간을 계산한다. 단계 종료는 min(단계 시작 + 단계 예산, 전체 종료 − 응답 여유)이다. 제출 전·큐에서 꺼낸 직후·I/O 직전에 `canStart(최소 실행 단위)`를 확인한다. 순차 단계는 같은 전체 시한을 공유하고 큐 대기로 새 예산을 받지 않는다.

## 시간 제한 책임

| 책임 | 설정(목표 프로파일) | Phase 0 실측 | 운영 규칙 |
|---|---|---|---|
| HTTP 풀 임대 | `connectionRequestTimeout` 25ms | 30~33ms | 포화 시 즉시 실패, 실제 제휴사 도달과 구분 |
| HTTP 연결 | `ConnectionConfig.connectTimeout` 50ms | 52~56ms | DNS·TLS 범위 미검증(ADR-0002 한계) |
| HTTP 응답·읽기 | `responseTimeout` 425ms | 431~455ms | 비활동 제한. 본문 총 시간은 채택 시한으로 판정 |
| 요청별 제한 | `RequestConfig.copy(default)` + 잔여 예산 | 100ms 단축 → 101~102ms | 처음부터 만든 설정은 기본 임대 제한을 잃음 |
| 본문 상한 | 256 KiB | 266,240B에서 `cancel()` | 닫기만 하면 남은 본문을 끝까지 읽음 |
| DB 연결 획득 | Hikari `connectionTimeout` 250ms(하한) | 260ms | 논리 예산 200·150ms로 설정하지 않음 |
| DB 쿼리 | `setQueryTimeout` 초 단위 | 1초 → 1,029ms, 서버 쿼리 종료 | 하위 초 예산 보장 수단 아님 |
| DB 소켓 | Connector/J `socketTimeout` | 500ms → 연결 무효, 서버 쿼리 계속 | 서버 종료 수단 아님 |
| 실행 대기 | 제한 Executor + 유한 큐 + `Future.get(timeout)` | 큐 포화 거부, 만료 작업 I/O 미시작 | 영역별 Executor 분리 |
| 진행 중 제휴사 호출 | 요청별 임대·응답 제한 = min(설정, 잔여 제휴사 단계) | 잔여 120ms·설정 300ms → 약 120ms에 종료, 3s 설정·550ms 단계 → 550ms에 종료(Phase 4) | 1ms 미만이면 미전송(`BUDGET_EXHAUSTED`, 경과 시간과 무관하게 표본 제외). 전송 후 줄인 제한(임대→풀 시간 초과, 응답→읽기 시간 초과)이 만료된 경우만 `DEADLINE_CUT`(`deadline_cut`). 400ms 이하 절단은 표본 제외, 400ms 초과 절단은 느린 성공 표본(Resilience4j 판정과 같은 `>`) |

동적 설정을 확인하지 못한 경로는 유한한 고정 제한과 결과 대기 상한을 쓴다. 0 또는 지원 최소값 미만의 잔여 예산이면 새 작업을 시작하지 않는다.

## Circuit Breaker

작업별(조회·재확인) 인스턴스: `COUNT_BASED` 20, `minimumNumberOfCalls` 10, `failureRateThreshold` 50%, `slowCallDurationThreshold` 400ms, `slowCallRateThreshold` 50%, `waitDurationInOpenState` 10s, `permittedNumberOfCallsInHalfOpenState` 3, 자동 HALF_OPEN 전환·Retry 비활성, `ignoreExceptions` = 명시적 선택 오류, 허가 후 예산 소진.

| 결과 | 표본 |
|---|---|
| 정상·정상 품절·요금제 삭제 | 성공(느리면 slow) |
| 유효 응답이 요청 시한 뒤 도착(`LATE_RESULT`) | 성공(느리면 slow). 응답에는 쓰지 않고 `UNKNOWN`/`UNAVAILABLE` |
| Timeout·연결 실패·5xx·429·401/403·미확인 4xx·계약 위반 | 실패 |
| 계약상 선택 오류, 허가 후 예산 소진 | 제외(허가 반환) |
| 서킷 차단·Bulkhead 거부·호출 전 매핑 누락·예산 부족 | 서킷에 들어가지 않음 |

OPEN → HALF_OPEN은 자동 전환 없이 다음 유입 요청에서 일어난다. Resilience4j 2.4.0은 `clock.instant()`가 OPEN 시각 + 10초보다 **엄격히 뒤**일 때만 시험 호출을 허가한다(정확히 10초에는 OPEN 유지). 앱 재시작 직후 JIT 컴파일 중에는 정상 제휴사 호출도 425ms를 넘을 수 있어 서킷이 워밍업 몇 초 안에 열릴 수 있다(Phase 2 실험에서 관찰, 약 10초 뒤 시험 호출로 회복). 비교 실험은 측정 시작 시 CLOSED인 실행만 유효로 본다.

## Bulkhead와 조합 순서

`사전 확인(매핑·예산) → SemaphoreBulkhead(대기 0, 제휴사 공유) → Circuit Breaker → 시한 재확인 → HTTP → 계약 검증 → 기록 → finally Bulkhead 반환`. 상한은 min(제휴사 안전 동시성, 제휴사 HTTP 풀, 배정 가능 작업 스레드)으로 정하고 Phase 2 기록으로 확정한다. Phase 0에서 확인한 불변식은 ADR-0004에 있다.

## 구현과 관측

- `offer.internal.adapter.out.resilience.ResilientSupplierOfferPort`가 HTTP 어댑터를 감싼다. 거부(`CIRCUIT_OPEN`, `BULKHEAD_FULL`)는 HTTP·서킷 표본 없이 `UNKNOWN`/`PRICE_CHECK_UNAVAILABLE`로 변환된다.
- 설정: 기본(`application.properties`)은 가드 OFF(비교군 1·2 공통 기준). 프로파일 `cg2`(목표 HTTP 제한), `cg3`(+ 서킷), `cg4`(+ Bulkhead 12)가 9.3절 비교군 2~4다. Bulkhead 상한 12는 6.3절 예시값이며 실험 결과로 확정한다.
- 지표: `triprush.supplier.resilience.rejections{operation,reason}`, `triprush.supplier.circuit.state{operation}`(0 CLOSED, 1 OPEN, 2 HALF_OPEN), `triprush.supplier.circuit.transitions{operation,from,to}`, `triprush.supplier.circuit.buffered`, `triprush.supplier.bulkhead.available`·`max`. 물리 시도는 기존 `triprush.supplier.http.attempts`다.

## Fallback과 Retry

- 숙소 기본 정보 실패는 조합을 중단한다(`503 STAY_DATA_UNAVAILABLE`). 제휴사·리뷰 Fallback은 서로 독립이다.
- 확인되지 않은 가격·재고는 반환하지 않는다(`UNKNOWN`, `PRICE_CHECK_UNAVAILABLE`).
- Retry는 비활성이다. HttpClient 기본 재시도도 반드시 끈다(기본값은 503·429를 다시 보냄).

## Phase 2 검증 상태

- 완료(커밋 54d3bf5): 가짜 시계로 OPEN 10초 실값과 경계, HALF_OPEN 시험 3건·동시 4번째 거부·복구·재장애, 무시 결과와 HALF_OPEN 허용권, 늦은 정상 응답의 slow 성공, 동시 과부하 20건 5회 반복의 허용권 반환. WireMock에서 OPEN 동안 물리 요청 0건과 HTTP 연결 반환.
- 완료: 9.3절 비교군 1~4와 Deadline 분리 비교, 41/41 유효(`docs/experiments/phase2/README.md`, gate `phase2-resilience`). 2초 지연 p95 중앙값 2055 → 438 → 7.0 → 8.1ms, 503 지속에서 서킷이 물리 요청을 약 75~80% 줄였다. 전체 시한 1s는 지연을 줄이지 못하고 늦은 결과만 버렸다(취소는 Phase 4). 장애 중 가격·품절 응답 0건, 종료 뒤 풀·허용권·Tomcat은 0.3s 안에 반환됐다.
- 남음: 가격 재확인 경로 부하 복구 실험, 80:20 혼합 부하의 공유 Bulkhead 상한 검증.

## Phase 4 결과

- 완료: 9.3절 비교군 4 ↔ 5, R=110에서 normal·review-delay 각 3회와 latency 1회, 14/14 유효(`docs/experiments/phase4/README.md`, gate `phase4-concurrency`, [ADR-0006](adr/0006-parallel-optional-areas.md)).
  - 정상 부하(리뷰 약 1ms): p50·p90·p99 차이는 0.4–1.2ms로 변동 폭 안이었다. 병렬군은 JVM 스레드 +28, CPU +약 15%였다.
  - 리뷰 100ms 지연: p50 157 → 104ms, p90 207 → 108ms, p99 308 → 205ms였다. 리뷰 시한 초과는 0.2%로 조금 늘었다.
  - 제휴사 2초 지연: 두 방식 모두 리뷰 영향이 0이었다. 종료 뒤 HTTP 임대·Bulkhead·Executor·Hikari·Tomcat은 0.7s 안에 반환됐다.
- 결정: 기본은 순차를 유지하고, 병렬은 프로파일 `cg5`로 둔다. 전환 조건은 리뷰 경로 지연이 의미 있게 커질 때다.
- 공통 변경: 제휴사 요청별 제한으로 진행 중 호출이 단계 시한을 넘지 않는다. 이 변경은 순차 모드에도 적용된다. Phase 2 Deadline 비교의 "취소는 Phase 4" 항목이 여기서 구현됐다.
- 독립 리뷰(`ecc:java-reviewer`) 반영: 단계 시한을 넘기는 대기·자원 누수·MDC 누수는 없었다. 줄인 제한 아래의 모든 시간 초과를 `deadline_cut`으로 처리하면 느린 제휴사가 서킷 표본에서 빠질 수 있다는 지적을 받아, 실제로 줄인 제한이 만료된 경우만 절단으로 분류하고 400ms 이상 걸린 절단은 느린 표본으로 기록한다(`deadlineCutPastTheSlowThresholdIsASlowSampleSoTheCircuitStillOpens`). 병렬 조회 실행 예외는 원인을 로그로 남긴다. 이어 Codex 리뷰 반영: 미전송 예산 소진과 전송 후 절단을 `FailureKind.BUDGET_EXHAUSTED`/`DEADLINE_CUT`으로 나눠 미전송은 어떤 경우에도 표본이 되지 않게 했고, 느린 표본 경계를 400ms 초과로 맞췄으며, 임대·응답 제한 교차 조건 회귀를 추가했다.
- 알려진 한계: 연결 제한(200ms)은 풀 단위라 줄이지 않는다. 응답 제한은 읽기 간 비활동 제한이지 전체 호출 시간 상한이 아니다. 제한보다 짧은 간격으로 본문이 계속 흘러오면 한 호출의 전체 시간은 설정값을 넘을 수 있고, 호출자가 단계 시한에 대기를 끝낸 뒤에도 그 제휴사 스레드·HTTP 연결·Bulkhead 허가가 붙잡혀 있다. 본문 읽기 루프의 잔여 예산 확인(`LATE_RESULT`)은 다음 조각을 받은 뒤에만 동작한다. 유한 Executor·Bulkhead·연결 풀은 동시 점유량만 제한하고 회수 시점은 보장하지 않으므로, 이런 장애에서는 Bulkhead 거부(`bulkhead_full`)와 Executor 거부가 늘 수 있다. 절대 시한 기반 강제 중단(요청 abort)은 구현하지 않았고 후속 과제로 둔다.
- 남음: 선택 실험 Virtual Thread(미수행). Phase 2에서 남은 재확인 부하 복구·80:20 혼합 Bulkhead 검증은 Phase 5 실험 범위로 넘긴다.

## Phase 5 결과

- **완료:** Phase 2에서 넘긴 재확인 부하 복구와 80:20 혼합 Bulkhead 검증을 목표 조합(비교군 4 순차)에서 각 3회 실행했다. 모두 유효였다(`docs/experiments/phase5/README.md`, gate `phase5-performance`).
  - **재확인 장애 일정:** offers·price-check 503 60s → 정상 60s → 503 60s.
  - **서킷 전이:** 매회 CLOSED → OPEN → CLOSED → OPEN 순서였다. 해제 뒤 CLOSED까지 0.9–3.1s, 재장애 뒤 OPEN까지 0.2–1.9s였다.
  - **장애 구간 응답:** 장애 구간 재확인은 모두 `503 PRICE_CHECK_UNAVAILABLE`였다. `CONFIRMED`는 제휴사 성공 호출에서만 나왔다.
  - **80:20 혼합:** 두 연산의 서킷이 독립적으로 열리고 닫혔다. 재확인의 Bulkhead 거부는 0–2건으로, 공유 Bulkhead에서 상세가 재확인을 굶기지 않았다.
- **확인된 한계:** 공유 Bulkhead 12가 처리량의 첫 병목이다.
  - R에서도 순간 몰림으로 실행당 14–32건이 거부됐다.
  - 1.5R은 경계이고, 2R에서는 유효 요금 제공률이 76.8%로 떨어졌다.
  - 한도를 키우려면 실제 제휴사 동시 호출 한도 계약을 먼저 확인해야 한다.
