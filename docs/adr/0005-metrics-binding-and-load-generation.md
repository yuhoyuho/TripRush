# ADR-0005: 자동·직접 계측 경계와 부하 생성 조건

- Status: Accepted
- Date: 2026-12-12
- Deciders: 프로젝트 소유자 lyh(2026-12-12 검토 승인), Claude Code(초안·실행 검증)
- 관련: PROJECT_PLAN 7, 9.1~9.4, 14.2 `instrumentation`, `contract-fixture-cache` · 증거 `TEST-com.triprush.spike.phase0.InstrumentationTest.xml`, `k6-summary.json`, `k6-run.txt`

## Context

9.4절은 자동 등록 지표와 직접 계측을 Phase 0에서 구분하고, 실제 SQL·HTTP 호출 수와 교차 검증하라고 요구한다. 9.1절과 9.3절은 고정 유입률, 드롭 집계와 모든 비교군에 같은 k6 요청 제한을 요구한다.

## Decision

1. Actuator + `micrometer-registry-prometheus`로 `/actuator/prometheus`를 노출하고 `server.tomcat.mbeanregistry.enabled=true`를 둔다.
2. 자동 지표로 JVM·프로세스, Hikari(active/idle/pending/acquire/timeout), `http_server_requests`, Tomcat 스레드, Spring Executor를 사용한다.
3. HttpClient 5 풀 상태와 Caffeine 통계는 자동 노출되지 않으므로 직접 바인딩한다(풀 `PoolStats` 게이지, `CaffeineCacheMetrics`).
4. 제휴사 물리 시도는 어댑터 카운터 `triprush.supplier.http.attempts{operation,result}`로 세고 WireMock 요청 로그와 교차 검증한다. 태그는 유한한 값만 쓴다.
5. k6는 `constant-arrival-rate`, 요청 제한 `6s`(애플리케이션 후보 시한 5초보다 김), `dropped_iterations==0`과 `http_req_failed==0` 임계값으로 실행한다.

## Alternatives

- 서버 지표만 사용: 재시도·중복 호출 같은 물리 호출 증폭을 드러내지 못한다.
- k6 `constant-vus`: 응답 지연이 유입률을 낮춰 비교군 간 부하가 달라진다.

## Consequences

- 스크레이프에서 91개 지표 계열을 확인했다. `jvm_gc_pause_seconds`는 첫 GC 이후에만 생기므로 기동 직후 필수 지표로 보지 않는다.
- 교차 검증에서 기본 `RestClient.create()`는 논리 3회가 WireMock 6회 도달이었고, 재시도를 끈 클라이언트는 카운터 3 = 도달 3이었다(ADR-0002).
- k6 v2.0.0 15초 실행: 목표 20 iterations/s, 반복 300·요청 300·WireMock 도달 300, 드롭 0, 실패 0, p95 62.5ms. WireMock 컨테이너는 1 vCPU / 512 MiB로 실행했다.
- 같은 키 동시 미스 30건에서 `Cache.get(key, loader)`는 DB 로딩 1회, `getIfPresent → put` 비교군은 30회였다. 실패·null 로딩은 캐시에 남지 않았다.
- 한계(`VALIDATED_WITH_LIMITS`): CI 컨테이너 실행은 CI가 아직 없어 로컬 Docker(29.5.2, linux/arm64)에서만 확인했다. Prometheus·Grafana 서버 수집과 대시보드 조회는 Phase 5에서 확인했다. Prometheus v3.13.7이 5초 간격으로 수집했고(실행마다 측정 구간 `up` = 1, 원본 `docs/experiments/phase5/runs/*-prometheus.json`), Grafana 13.3.3 프로비저닝 대시보드의 20개 패널 쿼리가 오류 없이 응답했다(`docs/experiments/phase5/dashboard-check.json`).
