# Phase 4 병렬 조회 실험 (PROJECT_PLAN 8, 9.2 Parallel Query Test, 9.3 비교군 4 ↔ 5)

- **검증 gate:** `phase4-concurrency`
  - 태그 `concurrency`: 실제 스레드로 병렬 조합의 계약을 확인한다(`ParallelDetailServiceTest`). MySQL·WireMock으로 병렬 모드 API 계약과 자원 반환도 확인한다(`ParallelDetailApiIntegrationTest`). 자원 반환은 진행 중 호출을 시한에 자른 뒤 HTTP 연결·Bulkhead·Executor·DB 연결을 본다.
  - 태그 `concurrency-evidence`: `Phase4ConcurrencyEvidenceTest`가 이 폴더의 기록을 원본 k6 요약(SHA-256)과 대조한다. 적용 설정, 실행 뒤 자원 반환, 결정 근거 수치도 함께 확인한다.
- **앱 코드:** 실행 시점의 작업 트리(커밋 `16c19cb` + Phase 4 변경, `environment.json`의 `worktree_dirty`·`source_sha256`·`app_jar_sha256`). 실행 이후 `src/main` 변경은 없다.
- 정책과 결정: `docs/RESILIENCE_POLICY.md` "Phase 4 결과", [ADR-0006](../../adr/0006-parallel-optional-areas.md).

## 구현 요약

| 항목 | 내용 |
|---|---|
| 병렬 대상 | 상세의 리뷰·제휴사 객실 조회. 필수 숙소 조회는 요청 스레드에서 먼저 실행하고, 실패·미존재·과거 체크인이면 아무 작업도 제출하지 않는다. 가격 재확인은 순차다. |
| 실행 자원 | `ParallelLookups`: 영역별 고정 크기 `ThreadPoolExecutor` + `ArrayBlockingQueue` + `AbortPolicy`. 리뷰 16 스레드/큐 32, 제휴사 12 스레드(공유 Bulkhead 12와 같음)/큐 12 |
| 시한 | 두 단계 모두 제출 시점에 시작하고 같은 `RequestDeadline`의 전체 종료를 공유한다. 대기는 `Future.get(단계 잔여)`라서 한 영역을 기다려도 다른 영역의 시한이 늘지 않는다. 큐에서 꺼낸 작업은 I/O 전에 `canStart`를 다시 확인한다(`EXPIRED_BEFORE_START`). 시한이 지나면 큐에 남은 작업은 제거하고, 실행 중인 작업의 결과는 버린다. |
| 진행 중 호출 | 제휴사 요청마다 임대·응답 제한을 min(설정, 잔여 단계 예산)으로 줄인다(`RequestConfig.copy`). 잔여 1ms 미만이면 보내지 않는다(0은 무한). 줄인 제한이 만료되면 `deadline_cut`으로 세고 서킷 표본에서 제외한다(`BUDGET_EXHAUSTED`). |
| 영역별 실패 | 거부·실패는 리뷰 `UNAVAILABLE`, 객실 `UNKNOWN(SUPPLIER_FAILURE)`이다. 시한 초과는 `UNKNOWN(BUDGET_EXHAUSTED)`. 다른 영역에는 영향이 없다. |
| 컨텍스트 | 요청 진입 시 MDC `requestId`를 생성한다. 작업 제출 때 MDC를 명시적으로 복사하고 작업 뒤 비운다. 트랜잭션·Entity는 스레드를 넘지 않는다(각 모듈 호출이 자기 읽기 경계를 연다). |
| 계측 | `triprush.detail.lookups{area,result}`(adopted·rejected·timeout·expired_before_start·failed·interrupted), `triprush.detail.lookup.queue.wait{area}`, `executor_*{name=detail.review/supplier}`, `triprush.supplier.http.attempts{result=deadline_cut}` |

## 비교 실험 (`runs/`, `results.json`)

**실행:** `python3 perf/concurrency.py` (2026-12-15 00:53 – 01:54 KST, AC 전원·저전력 모드 OFF, 14/14 유효). 배터리 전원에서 시작한 첫 시도는 러너가 실행 전에 거부해 기록이 없다.

| 항목 | 값 |
|---|---|
| 자원·데이터 | Phase 1–3과 같다. 앱 2 CPU/1 GiB, MySQL 1 CPU/1 GiB, WireMock 1 CPU/512 MiB, seed 20261212, 숙소 20,000 |
| 부하 | R = 110 req/s, k6 `constant-arrival-rate`, 워밍업 60s + 측정 180s, 고정 섞음 순서 균등 요청(`perf/k6/detail-resilience.js`) |
| 고정 조건 | 비교군 4 설정(`cg4`: 목표 HTTP 25/50/425ms, 서킷, 공유 Bulkhead 12), 캐시 OFF, 재시도 OFF, 공통 Deadline(전체 5s, 제휴사 4s, 리뷰 150ms, 숙소 200ms, 여유 100ms) |
| 변수 | 비교군 4 순차(`cg4`) ↔ 비교군 5 병렬(`cg4,cg5`) |
| 시나리오 | `normal`: 정상 제휴사(50/100/200ms를 80/15/5%), 리뷰 원래대로(약 1ms). `review-delay`: 같은 조건에 리뷰 조회마다 100ms 지연(DB 호출 전, 연결 미점유, 실험 전용 `triprush.experiment.review-delay`). `latency`: 측정 시작부터 제휴사 2초 지연(격리 확인, 1회) |
| 반복 | `normal`·`review-delay` 3회. 회차마다 순서를 교차했다(r1 g4→g5, r2 g5→g4, r3 g4→g5). 실행마다 앱을 재생성했다(서킷 CLOSED·큐 비움). |
| 카운터 | 측정 시작(60s) 스냅샷부터 k6 종료까지의 증분 |

유효성 규칙(실행 전 고정, Phase 2–3과 같음): k6 종료 코드 0, 드롭 0, 달성률 ≥ 98%, 응답 계약 check 100%, 측정 시작 시 서킷 CLOSED, 종료 뒤 30s 안에 자원 반환, 측정 시작 스냅샷 오차 ≤ 1s, AC 전원·저전력 모드 OFF·1분 부하 ≤ 6. 이번에는 HTTP 임대·Bulkhead·Executor active/queued·Hikari active·Tomcat 반환을 모두 봤다.

### 지연 (r1 / r2 / r3, ms)

| 시나리오 | 군 | p50 | p90 | p95 | p99 |
|---|---|---|---|---|---|
| normal | 4 순차 | 55.1 / 55.6 / 55.4 | 104.9 / 105.5 / 105.0 | 119.3 / 202.1 / 125.4 | 205.3 / 206.3 / 205.8 |
| normal | 5 병렬 | 54.7 / 55.2 / 55.0 | 104.2 / 104.8 / 104.3 | 201.3 / 201.7 / 201.5 | 204.6 / 205.7 / 205.0 |
| review-delay | 4 순차 | 156.7 / 157.2 / 156.8 | 206.9 / 207.9 / 207.1 | 302.4 / 303.7 / 222.4 | 307.9 / 309.2 / 308.1 |
| review-delay | 5 병렬 | 103.9 / 104.2 / 103.8 | 107.9 / 108.6 / 106.7 | 201.8 / 201.9 / 201.5 | 205.1 / 205.2 / 204.3 |
| latency | 4 순차 | 2.9 | 3.6 | 3.8 | 5.4 |
| latency | 5 병렬 | 3.0 | 3.8 | 4.0 | 5.9 |

- p95는 제휴사 지연 등급 경계(상위 5% = 200ms 등급)에 걸려 있다. 그래서 같은 조건에서도 약 120ms와 약 200ms 사이를 오간다(normal g4 r1·r3, review-delay g4 r3). p95만으로 두 군을 비교하지 않고 p50·p90·p99를 함께 본다.
- 측정 구간 요청은 회차마다 19,800–19,801건이다.

### 응답 상태와 자원 (r1 / r2 / r3)

| 시나리오 | 군 | 객실 UNKNOWN | 원인 | 리뷰 UNAVAILABLE | JVM 스레드 최대 | 프로세스 CPU 평균 | Tomcat busy 최대 | 반환(k6 종료 후) |
|---|---|---|---|---|---|---|---|---|
| normal | 4 | 3 / 29 / 5 | Bulkhead 포화 `bulkhead_full` 같은 수 | 0 / 0 / 0 | 62 / 67 / 60 | 0.094 / 0.105 / 0.094 | 12 | 0.03s |
| normal | 5 | 0 / 4 / 3 | 제휴사 Executor 큐 포화 `rejected` 같은 수 | 0 / 0 / 1 | 91 / 89 / 91 | 0.113 / 0.123 / 0.109 | 11–12 | 0.03s |
| review-delay | 4 | 33 / 49 / 5 | `bulkhead_full` | 15 / 23 / 0 | 70 / 79 / 68 | 0.116 / 0.120 / 0.103 | 28 / 23 / 23 | 0.46 / 0.02 / 0.03s |
| review-delay | 5 | 6 / 6 / 4 | Executor `rejected` | 41 / 40 / 35 (리뷰 `timeout` 39 / 40 / 35) | 94 / 107 / 94 | 0.116 / 0.119 / 0.101 | 15 | 0.03 / 0.05 / 0.69s |
| latency | 4 | 19,801 | `circuit_open` 19,702, `bulkhead_full` 38, 물리 timeout 69 | 0 | 55 | 0.080 | 13 | 0.01s |
| latency | 5 | 19,801 | `circuit_open` 19,711, Executor `rejected` 27, 물리 timeout 72 | 0 | 89 | 0.087 | 25 | 0.02s |

- 큐 대기 평균: 리뷰 0.04–0.20ms, 제휴사 0.09–0.27ms. Executor 최대 사용은 normal 리뷰 1, 제휴사 10–11이다. review-delay에서는 리뷰 12, 제휴사 11이다. latency에서는 서킷이 열리기 전 제휴사 12/12 + 큐 12/12가 찼다.
- 병렬군 제휴사 Executor는 12 스레드로 Bulkhead(12)와 같아 Bulkhead 거부가 0이다. 같은 동시성 상한이 Executor 큐 앞에서 적용된다. 대기 큐 12가 있어 순간 집중을 흡수하므로 UNKNOWN이 적었다(normal 0–4 vs 3–29, review-delay 4–6 vs 5–49).
- 모든 실행에서 k6 종료 뒤 0.7s 안에 HTTP 임대 0, Bulkhead 허용권 전부, Executor active·queued 0, Hikari active 0, Tomcat busy ≤ 1로 돌아왔다.

## 관찰과 해석

1. **정상 부하에서는 병렬화로 줄일 대기가 없다.** 리뷰 조회는 약 1ms이고 임계 경로는 제휴사(50/100/200ms)다. p50·p90·p99 차이는 0.4–1.2ms로 반복 간 변동 폭 안이다. 반면 JVM 스레드는 +약 28개(전용 Executor 28개), CPU 평균은 +약 15%(0.094–0.105 → 0.109–0.123) 늘었다.
2. **리뷰가 느리면 대기가 겹친다.** 리뷰 100ms 지연에서 p50은 157 → 104ms(−53ms), p90은 207 → 108ms(−99ms), p99는 308 → 205ms(−103ms)였다. 세 반복 모두 병렬군의 최댓값이 순차군의 최솟값보다 50ms 이상 작다. 응답 시간은 합(리뷰 + 제휴사)에서 최댓값(max(리뷰, 제휴사))으로 바뀌었다. Tomcat busy 최대도 23–28에서 15로 줄었다.
3. **대가: 리뷰 시한 초과가 조금 늘었다.** review-delay에서 리뷰 UNAVAILABLE이 0–23건에서 35–41건이 됐다(전체의 0.18–0.21%). 리뷰 단계 150ms에 100ms 지연을 넣어 여유가 50ms다. 스레드 전환과 2 CPU에서 늘어난 스레드 경쟁이 그 여유를 잠식한 것으로 본다(큐 대기 평균은 0.2ms 이하). 가격·품절 오류나 계약 위반은 없다.
4. **격리는 두 방식 모두 유지됐다.** 제휴사 2초 지연에서도 리뷰 UNAVAILABLE은 0이다. 병렬군의 리뷰 작업은 전용 Executor에서 모두 채택됐다(거부·timeout 0). 서킷이 열리기 전 짧은 구간에는 제휴사 Executor가 가득 차 27건을 거부했다. 순차군에서는 Bulkhead가 38건을 거부했다. 두 군 모두 서킷이 열린 뒤 p95는 4ms 수준이다.
5. **잔여 작업이 남지 않았다.** 부하 종료 뒤 자원은 1초 안에 돌아왔다. 통합 테스트에서는 설정 응답 제한 3초인 호출이 제휴사 단계 550ms에 잘렸고, 연결·허용권·스레드는 응답 뒤 300ms 안에 반환됐다(`ParallelDetailApiIntegrationTest`).

## 결정

**기본 실행 방식은 순차(비교군 4)로 유지한다.** 병렬(비교군 5)은 `cg5` 프로파일(`triprush.detail.execution=parallel`)로 검증된 대안으로 남긴다.

- 근거: PROJECT_PLAN 9.2 판단 기준은 "반복 실행에서 지연 감소가 변동 폭을 넘어야 기본 전환을 검토"다. 현재 데이터 규모에서 리뷰 조회는 약 1ms라 정상 부하에서 감소가 없다. 스레드·CPU 비용만 늘었다.
- 전환 조건: 리뷰 경로의 지연이 의미 있게 커지면(예: 운영 측정에서 리뷰 p50이 수십 ms 이상, 또는 리뷰가 원격 호출로 바뀌는 경우) 병렬로 전환한다. 이번 review-delay 결과(p50 −53ms, p99 −103ms)가 그 효과의 크기다. 전환할 때는 리뷰 단계 예산의 여유(이번 50ms)와 리뷰 Executor 크기를 함께 재검토한다.
- 공통 반영: 제휴사 요청별 제한(잔여 예산 절단)은 두 방식 모두에 적용된다. 진행 중 호출이 단계 시한을 넘지 않게 한다.

## 수행하지 않은 것과 한계

- 선택 실험인 Virtual Thread는 수행하지 않았다(PROJECT_PLAN 8 "별도 선택 실험"). 병렬 기본 전환을 하지 않았으므로 대기 비용 비교의 실익이 작다고 판단했다. 이후 병렬로 전환할 때 같은 자원 상한에서 비교한다.
- 리뷰 지연은 애플리케이션 안에서 DB 호출 전에 넣은 인공 지연이다. DB 연결을 잡지 않으므로 실제 느린 쿼리의 커넥션 점유·풀 경합은 재현하지 않는다.
- 단일 호스트(Docker Desktop, arm64)에서 앱·DB·WireMock·k6를 함께 돌렸다. CPU·스레드 비용은 이 환경의 상대값이다.
- 가격 재확인 경로는 병렬화 대상이 아니라 비교하지 않았다. 순차 계약 회귀는 기존 `critical`·`integration` 게이트가 확인한다.
