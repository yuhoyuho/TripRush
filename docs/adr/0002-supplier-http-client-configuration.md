# ADR-0002: 제휴사 HTTP 클라이언트 구성과 제한

- Status: Accepted
- Date: 2026-12-12
- Deciders: 프로젝트 소유자 lyh(2026-12-12 검토 승인), Claude Code(초안·실행 검증)
- 관련: PROJECT_PLAN 5.4, 6.1, 9.3, 14.2 `http-client` · 증거 `docs/experiments/phase0/junit/TEST-com.triprush.spike.phase0.HttpClientLimitsTest.xml`

## Context

6.1절은 풀 임대·연결·응답 제한을 분리하고, 요청별 잔여 예산 적용과 본문 상한 중단·연결 정리를 실행으로 확인하라고 요구한다. 5.4절은 자동 리다이렉트와 재실행을 비활성화하고, 압축 해제 후 256 KiB 상한을 요구한다.

## Decision

`RestClient` + `HttpComponentsClientHttpRequestFactory` + Apache HttpClient 5.6.5 Classic을 사용한다.

1. 공유 `PoolingHttpClientConnectionManager`에 총/경로별 상한을 둔다. 연결 시간은 `ConnectionConfig`, 풀 임대와 응답 시간은 `RequestConfig`로 정한다.
2. `disableAutomaticRetries()`, `disableRedirectHandling()`을 필수로 적용한다. 기본 클라이언트(`RestClient.create()`)는 503을 한 번 더 보내 논리 3회가 실제 6회 도달했다.
3. 제휴사 클라이언트는 `disableContentCompression()`으로 압축을 요청하지 않는다. 압축을 받으면 서버가 본문을 모아 보내 읽기 비활동 제한의 의미가 바뀐다. 압축을 받는 경로에서도 해제 후 바이트로 상한을 적용할 수 있음을 확인했다.
4. 요청별 제한은 `HttpContext`의 `RequestConfig`로 적용하되 반드시 `RequestConfig.copy(default)`로 만든다. 처음부터 만든 설정은 클라이언트 기본값 전체를 대체해 25ms 임대 제한이 사라졌다.
5. 본문 상한 초과 시 남은 본문을 닫기 전에 요청을 `cancel()`한다. 스트림만 닫으면 연결 재사용을 위해 남은 청크를 끝까지 읽는다.
6. 응답 제한은 읽기 비활동 제한이다. 본문 전체 소비 시간은 작업 채택 시한으로 따로 판정한다.

## Phase 1 구현 보완 (2026-12-12)

- 어댑터는 `RestClient` 대신 같은 HttpClient 5.6.5 Classic의 `executeOpen`을 직접 쓴다. 본문 상한 초과·상태 코드만으로 실패가 정해진 응답에서 닫기 전에 `cancel()`해야 하는데(결정 5), `RestClient`의 응답 닫기는 남은 본문을 소비한다. 풀·제한·재시도/리다이렉트/압축 비활성은 결정 1~3 그대로다.
- Phase 1은 비교군 1의 안전 프로파일(임대 100ms, 연결 200ms, 응답 3s, 풀 50)을 기본값으로 쓰고 요청별 단축 없이 고정값 모드로 실행한다. 응답 후 단계 시한이 지났으면 결과를 채택하지 않는다(`budget_exhausted`). 목표 프로파일 비교는 Phase 2다.
- 물리 시도 카운터 `triprush.supplier.http.attempts{operation,result}`의 result는 `success, invalid_selection, http_status, contract_violation, timeout, connect, pool_timeout, io, budget_exhausted`로 유한하다. 풀 게이지는 `triprush.supplier.http.pool{state}`.

## Alternatives

- JDK `HttpClient` 기반 팩토리: 풀 임대 제한과 풀 지표가 없어 6.1절 책임을 분리할 수 없다.
- 압축 허용: 대역폭은 줄지만 비활동 제한이 본문 지연을 드러내지 못하고, 해제 후 상한을 항상 별도로 측정해야 한다.
- 요청마다 클라이언트 생성: 공유 풀 상한과 재사용이 깨진다.

## Consequences

| 목표 HTTP 프로파일 | 설정 | 실측 |
|---|---|---|
| 풀 임대 | 25ms | 포화 시 30~33ms에 `ConnectionRequestTimeoutException` |
| 연결 | 50ms | 비라우팅 주소에서 52~56ms에 실패 |
| 응답(헤더 지연) | 425ms | 431~455ms에 `SocketTimeoutException` |
| 요청별 단축 | 100ms | 101~102ms에 실패 |
| 느린 본문 | 200ms 간격 10청크 | 2,030~2,048ms에 성공(비활동 제한 미초과) |
| 본문 상한 | 256 KiB, chunked | 266,240B 읽고 `cancel()`, 1,371ms에 종료, 풀 leased 0·available 0(폐기) |

- 한계: DNS·TLS·프록시 CONNECT 적용 범위는 로컬 HTTP로 검증하지 않았다(`VALIDATED_WITH_LIMITS`). 비라우팅 주소의 실패 형태는 네트워크 환경에 따라 다를 수 있다. TLS를 쓰는 제휴사가 생기면 이 ADR을 갱신한다.
- HttpClient 풀 지표는 Actuator가 자동 노출하지 않으므로 어댑터에서 직접 바인딩한다(ADR-0005).
