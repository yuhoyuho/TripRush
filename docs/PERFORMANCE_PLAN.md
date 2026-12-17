# Performance Plan

시나리오·비교 기준·지표 분모와 측정 절차다. 시나리오 정의와 가설은 PROJECT_PLAN 9절을 따르고, 이 문서는 실행 환경·도구 설정·기록 형식을 고정한다.

## 실행 환경 기준

| 항목 | Phase 0 확인값 | 실험 고정값 |
|---|---|---|
| 호스트 | macOS 26.6.2, Apple Silicon, Docker 29.5.2(linux/arm64, 10 CPU, 7.75 GiB) | 실험마다 기록 |
| 앱 | JDK 21.0.10, Boot 4.1.3 | 2 vCPU / 1 GiB, 힙·스레드·풀 크기 기록 |
| MySQL | `mysql:8.4.13@sha256:32e5836c…` | 1 vCPU / 1 GiB |
| WireMock | `wiremock/wiremock:3.13.2@sha256:0d4ecb3e…` | 1 vCPU / 512 MiB(Phase 0에서 이 제한으로 실행) |
| k6 | v2.0.0 | 앱과 별도 자원, 호스트 CPU 함께 관측 |

호스트 Docker 메모리(7.75 GiB)는 초기 후보(앱 1 GiB + MySQL 1 GiB + WireMock 512 MiB + Prometheus·Grafana)를 수용한다.

## k6 설정

- 실행기: `constant-arrival-rate`(유입률 고정). `preAllocatedVUs`와 `maxVUs`를 기록하고 드롭이 생기면 결과에서 제외한다.
- 요청 제한: 모든 비교군 `timeout: '6s'`(애플리케이션 후보 시한 5초 + 여유).
- 임계값: 정상 성능 시나리오 `dropped_iterations count==0`. Stress·Spike의 드롭은 한계 관측값으로 기록한다.
- Phase 0 스모크(`spikes/phase0/k6/arrival-rate-smoke.js`): 목표 20/s × 15초, 반복 300·요청 300·WireMock 도달 300, 드롭 0, 실패 0, p95 62.5ms.

## 기준 유입률 R

Phase 1 예비 실험에서 10 req/s부터 10 req/s씩 올린다. 생성기 드롭·대기열 증가·풀 포화 전 안정 단계를 `R`로 잡고 측정 전 고정한다.

**Phase 1 결정: R = 110 req/s** (2026-12-12, `docs/experiments/phase1/`). 120 req/s에서 첫 HTTP 실패가 났다. 순차 기준선 3회 측정 구간 p50 55.0–55.3ms, p95 131.0–201.7ms(중앙값 178.8ms), p99 205.4–205.7ms, 드롭·실패·부분 응답 0. p95는 제휴사 지연 등급 경계에 걸려 흔들리므로 비교는 회차별 분포와 p50·p99를 함께 쓴다. Phase 2–5 비교군은 같은 R과 워밍업 60s·측정 180s·3회 조건을 쓴다.

## 지표와 분모

| 지표 | 분모·출처 |
|---|---|
| 상세 p50/p95/p99 | k6 왕복, 서버는 `http_server_requests_seconds`(경로 템플릿 태그) |
| HTTP 성공·실패율 | 실제 시작 요청, 드롭 별도 |
| 부분 응답률 | 상세 200 중 `partial=true` |
| 요금 상태 확인율·유효 요금 제공률 | 요금 조회가 기대되는 상세 요청 |
| 제휴사 물리 시도 | `triprush.supplier.http.attempts{operation,result}` + WireMock 요청 로그 교차 확인 |
| DB·캐시 | `hikaricp_connections_*`, 실제 SQL 수(테스트 계측), Caffeine 직접 바인딩 |
| 런타임 | JVM·GC·CPU, `tomcat_threads_*`, `executor_*`, HttpClient 풀 직접 게이지 |

자동 노출 확인 목록과 직접 계측 대상은 ADR-0005를 따른다. `jvm_gc_pause_seconds`는 첫 GC 이후 생긴다.

## 실험 절차와 기록

1. 이미지·자원 제한·설정·seed를 고정하고 캐시·서킷·큐를 초기화한다.
2. 워밍업 60초, 측정 180초, 3회 반복, 실험군 순서를 교차한다.
3. `docs/experiments/<실험 ID>/`에 커밋, 환경, 명령, 목표·실제 유입률, 원시 k6 요약(`--summary-export`), 주입 시각, 해석을 남긴다.
4. p95끼리 평균하지 않고 실행별 값과 중앙값·범위를 기록한다.
5. 생성기 한계로 목표 유입률을 못 낸 실행은 비교에서 제외하고 원인을 남긴다.

## Phase 5 결과 (2026-12-18, `docs/experiments/phase5/`)

- **실행:** 목표 조합(비교군 4 순차, 캐시 ON, 6.1절 예산)으로 normal·latency·stress·spike·recheck·mix를 각 3회 실행했다. 18/18 유효였고, 모든 단계에서 드롭 0, 생성기 VU 상한 미도달이었다.
- **9.5 가설은 모두 지지됐다.**
  - 정상 p95는 201.2–201.6ms, HTTP 성공률 100%, 유효 요금 제공률 99.84–99.93%였다.
  - 제휴사 2초 지연에서 p95는 4.3–4.7ms였다. 다만 서킷 차단으로 offers가 전부 UNKNOWN이었다.
- **Stress:** 안정 유입은 R이고 1.5R은 경계다(3회 중 1회 포화). 2R에서는 매회 Bulkhead가 포화했고 유효 요금 제공률이 76.8%였다.
- **병목:** 병목은 제휴사 공유 Bulkhead 12다. 앱 CPU는 8% 이하, Hikari pending 0, Tomcat busy ≤ 14였다.
- **과부하 신호:** 과부하에서는 빠른 부분 응답 때문에 p95가 오히려 내려간다. 그래서 과부하 신호는 유효 요금 제공률과 `bulkhead_full` 거부 수로 본다.
- **Spike:** 3R 15초 뒤 tail 구간에서 3회 모두 대기열이 복귀했다.
- **관측:** Prometheus 서버 수집과 Grafana 대시보드 20개 패널 조회를 확인했다(병렬 전용 1개 제외 19개에 데이터).
