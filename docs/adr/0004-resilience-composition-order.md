# ADR-0004: Bulkhead → Circuit Breaker 조합과 표본 분류

- Status: Accepted
- Date: 2026-12-12
- Deciders: 프로젝트 소유자 lyh(2026-12-12 검토 승인), Claude Code(초안·실행 검증)
- 관련: PROJECT_PLAN 6.1~6.3, 8, 14.2 `resilience-combination`, `request-deadline` · 증거 `TEST-com.triprush.spike.phase0.ResilienceCombinationTest.xml`, `TEST-com.triprush.spike.detail.internal.RequestDeadlineTest.xml`

## Context

6.3절은 `v2.4.0` 소스 분석으로 `Supplier Adapter 사전 확인 → Semaphore Bulkhead → Circuit Breaker → HTTP Client → Response Contract Validation` 순서를 제안하고, HALF_OPEN 허용권·무시 예외·동시 거부의 불변식을 실제 버전에서 확인하라고 요구한다. 6.1절과 8절은 단조 시계 기반 시한, 제한된 실행 자원, 늦은 결과 폐기와 잔여 작업 관측을 요구한다.

## Decision

Resilience4j 2.4.0 Core를 Programmatic하게 조합한다.

1. Bulkhead(`maxWaitDuration=0`)의 `tryAcquirePermission()`이 실패하면 Circuit Breaker에 들어가지 않는다.
2. 서킷 허가 실패(OPEN)는 HTTP를 호출하지 않고, 이미 얻은 Bulkhead 허용권은 `finally`에서 반환한다.
3. 서킷 허가 후 시한이 소진됐으면 전송하지 않고 무시 예외(`BudgetExhausted`)로 `onError`를 호출해 허가를 반환한다. 명시적 선택 오류(`SelectionRejected`)도 무시 예외다.
4. 물리 호출 결과는 `onSuccess`/`onError`로 한 번 기록하고, Bulkhead는 작업 경계에서 `onComplete()`로 정확히 한 번 반환한다.
5. `RequestDeadline`은 `LongSupplier` 단조 시계로 남은 시간을 계산하고, 단계 종료는 min(단계 시작+예산, 전체-응답 여유)다. 제한 Executor(`ThreadPoolExecutor` + 유한 큐)와 `Future.get(timeout)`으로 결과 대기를 제한하고, 큐에서 꺼낸 작업은 I/O 전에 시한을 다시 확인한다.

## Alternatives

- `Circuit Breaker → Bulkhead` 순서: Bulkhead 거부를 무시 예외로 정리하는 경로가 HALF_OPEN 허용 수를 바꿀 수 있다(6.3절 소스 분석).
- Resilience4j 애노테이션/스타터: 순서와 프록시 경계를 테스트로 드러내기 어렵고 Boot 4 스타터 BOM 문제가 있다.
- `ThreadPoolBulkhead`: 큐 대기·취소 관리가 추가되고 동기 MVC에서 필요성이 확인되지 않았다.

## Consequences

- OPEN에서 물리 호출 0건, Bulkhead 허용권 즉시 반환, not-permitted 1건을 확인했다.
- 선택 오류 10건은 표본 0건이었고, 이후 실패 9건까지 CLOSED, 10번째(최소 호출 수)에서 OPEN이 됐다. 400ms 초과 성공은 slow 표본으로 기록됐다.
- HALF_OPEN에서 Bulkhead 거부 5건이 시험 허용권을 소비하지 않았고 시험 3건 성공 후 CLOSED가 됐다. 무시 예외 5건 뒤에도 시험 허가는 정확히 3개(4번째 거부)였다. HALF_OPEN 실패 3건은 OPEN으로 되돌렸다.
- 동시 20건에서 실행 4건·거부 16건, 최대 동시 4, 종료 후 허용권 4개 복귀, 서킷 표본 4건이었다.
- 시한: 예산·단계 계산, 순차 단계의 같은 전체 시한, 큐 포화 거부, 만료된 큐 작업의 I/O 미시작, 시한 뒤 결과 폐기와 잔여 작업 종료 관측을 확인했다.
- 테스트는 OPEN 대기만 100ms로 줄였다. 운영 초기값(10초)과 상태 전이 표본·동시 전이 경합 반복 시험은 Phase 2에서 확정한다.
- Phase 2 구현(커밋 54d3bf5): 결정 1~4를 `ResilientSupplierOfferPort`로 구현했다. 시한 뒤 도착한 유효 응답은 `LATE_RESULT`로 구분해 서킷에는 성공(느리면 slow)으로, 응답에는 `UNKNOWN`으로 쓴다. 운영 초기값 10초는 가짜 시계로 확인했고, 2.4.0은 대기 시각을 엄격히 넘긴 뒤에만 HALF_OPEN 시험을 허가한다.
