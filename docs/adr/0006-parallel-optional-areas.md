# ADR-0006: 상세 선택 영역의 병렬 실행과 기본 순차 유지

- Status: Accepted
- Date: 2026-12-15
- Deciders: 프로젝트 소유자 lyh(Phase 4 진행 지시), Claude Code(구현·실측)
- 관련: PROJECT_PLAN 6.1, 8, 9.2 Parallel Query Test, 9.3 비교군 4–5, ADR-0004 결정 5 · 증거 `docs/experiments/phase4/`, gate `phase4-concurrency`

## Context

8절은 리뷰와 객실 조회를 `CompletableFuture`와 제한된 전용 Executor로 병렬 실행하는 방식을 순차 기준선과 비교하라고 요구한다. 조건은 다음과 같다.
- 영역별 실행 자원을 분리한다.
- 같은 `RequestDeadline`을 쓰고, 대기 순서 때문에 다른 작업의 시한이 늘지 않아야 한다.
- 늦은 결과는 버린다.
- 진행 중 호출을 클라이언트 제한으로 끊는다.
- 컨텍스트는 명시적으로 전달한다.
- 효과가 변동 폭을 넘을 때만 기본으로 전환한다.

## Decision

1. `detail.internal.ParallelLookups`를 둔다. 영역(리뷰·제휴사)마다 고정 크기 `ThreadPoolExecutor`와 유한 `ArrayBlockingQueue`, `AbortPolicy`를 쓴다. 크기는 리뷰 16/32, 제휴사 12/12다. 제휴사 스레드 수는 공유 Bulkhead 상한과 같다.
2. `FutureTask` + `Future.get(단계 잔여)`로 결과 대기를 단계 종료에 묶는다. 이 구현이 단계별 절대 시한과 큐 제거(`ThreadPoolExecutor.remove`)를 가장 직접적으로 드러낸다. 시한이 지나면 `cancel(false)`와 큐 제거를 한다. 실행 중인 블로킹 I/O는 인터럽트하지 않는다.
3. 큐에서 꺼낸 작업은 `canStart`를 다시 확인한다. 거부·시한·실패는 영역별 fallback(`UNAVAILABLE`, `UNKNOWN`)으로 바꾼다.
4. 제휴사 HTTP 요청마다 임대·응답 제한을 min(설정, 잔여 단계 예산)으로 줄인다. 이 제한이 만료되면 `deadline_cut`으로 세고, 공급사 결함이 아니므로 서킷 표본에서 제외한다. 잔여 1ms 미만이면 전송하지 않는다.
5. 실행 방식은 `triprush.detail.execution`(`sequential` 기본, `parallel` = 프로파일 `cg5`)으로 고른다. **기본은 순차를 유지한다.**

## Alternatives

- `CompletableFuture.supplyAsync(..., executor).orTimeout(...)`: 동작은 같다. 다만 큐에 남은 작업 제거와 "꺼낸 뒤 재확인"을 별도로 만들어야 한다. 또 `orTimeout`의 스케줄러 스레드가 하나 더 생긴다.
- 공용 Executor 하나: 느린 제휴사가 리뷰 실행 자원을 독점할 수 있어 8절 요구에 어긋난다.
- 기본 병렬 전환: 정상 부하에서 p50·p90·p99 차이가 0.4–1.2ms로 변동 폭 안이었다. 스레드는 +28, CPU는 +약 15%였다.
- Virtual Thread: 선택 실험이다. 기본 전환을 하지 않았으므로 미수행이다.

## Consequences

- 리뷰가 100ms 느린 조건에서 병렬군은 p50 −53ms, p90 −99ms, p99 −103ms였다(세 반복 모두 변동 폭 초과). 리뷰 경로가 느려지면 `cg5`로 전환할 근거가 있다.
- 병렬군은 리뷰 단계 여유가 작을 때(150ms 예산에 100ms 지연) 리뷰 시한 초과가 조금 늘었다(0.2%).
- 진행 중 제휴사 호출은 순차·병렬 모두 단계 시한에서 끝난다. 통합 테스트에서 설정 3초 호출이 550ms에 잘렸고, 자원은 300ms 안에 반환됐다.
- 변경 조건: 리뷰 경로 p50이 수십 ms 이상이 되거나 원격 호출로 바뀌면 병렬 전환을 재평가한다. 이때 리뷰 단계 여유와 Executor 크기도 함께 다시 정한다.
