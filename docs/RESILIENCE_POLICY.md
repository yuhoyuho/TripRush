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

동적 설정을 확인하지 못한 경로는 유한한 고정 제한과 결과 대기 상한을 쓴다. 0 또는 지원 최소값 미만의 잔여 예산이면 새 작업을 시작하지 않는다.

## Circuit Breaker

작업별(조회·재확인) 인스턴스: `COUNT_BASED` 20, `minimumNumberOfCalls` 10, `failureRateThreshold` 50%, `slowCallDurationThreshold` 400ms, `slowCallRateThreshold` 50%, `waitDurationInOpenState` 10s, `permittedNumberOfCallsInHalfOpenState` 3, 자동 HALF_OPEN 전환·Retry 비활성, `ignoreExceptions` = 명시적 선택 오류, 허가 후 예산 소진.

| 결과 | 표본 |
|---|---|
| 정상·정상 품절·요금제 삭제 | 성공(느리면 slow) |
| Timeout·연결 실패·5xx·429·401/403·미확인 4xx·계약 위반 | 실패 |
| 계약상 선택 오류, 허가 후 예산 소진 | 제외(허가 반환) |
| 서킷 차단·Bulkhead 거부·호출 전 매핑 누락·예산 부족 | 서킷에 들어가지 않음 |

## Bulkhead와 조합 순서

`사전 확인(매핑·예산) → SemaphoreBulkhead(대기 0, 제휴사 공유) → Circuit Breaker → 시한 재확인 → HTTP → 계약 검증 → 기록 → finally Bulkhead 반환`. 상한은 min(제휴사 안전 동시성, 제휴사 HTTP 풀, 배정 가능 작업 스레드)으로 정하고 Phase 2 기록으로 확정한다. Phase 0에서 확인한 불변식은 ADR-0004에 있다.

## Fallback과 Retry

- 숙소 기본 정보 실패는 조합을 중단한다(`503 STAY_DATA_UNAVAILABLE`). 제휴사·리뷰 Fallback은 서로 독립이다.
- 확인되지 않은 가격·재고는 반환하지 않는다(`UNKNOWN`, `PRICE_CHECK_UNAVAILABLE`).
- Retry는 비활성이다. HttpClient 기본 재시도도 반드시 끈다(기본값은 503·429를 다시 보냄).

## Phase 2로 넘기는 검증

OPEN 10초 실값과 HALF_OPEN 표본, 동시 전이 경합 반복, 비교군 1~4와 Deadline 분리 비교, 응답 후 잔여 I/O·풀·허용권 반환 시각 기록.
