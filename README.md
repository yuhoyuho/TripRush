# TripRush

TripRush는 숙소 상세 조회와 객실 가격·재고 재확인을 위한 여행 상품 백엔드 프로젝트다. 숙소 정보, 객실 요금·재고, 리뷰 요약을 한 응답으로 제공하고, 제휴사 장애 시 조회 가능한 정보를 부분 응답으로 반환한다. 외부 장애 격리, 캐싱, 병렬 조회의 효과는 같은 조건에서 반복한 부하 실험으로 검증했다.

## 주요 기능

| API | 설명 |
| --- | --- |
| `GET /stays/{stayId}/detail` | 날짜·인원별 객실 요금·재고를 숙소 정보, 리뷰 요약과 함께 조회한다. 제휴사나 리뷰 조회가 실패하면 `offers.UNKNOWN`·`reviews.UNAVAILABLE`과 `partial=true`로 응답한다. |
| `POST /stays/{stayId}/price-check` | 상세 캐시를 우회해 로컬 판매 상태를 확인한 뒤 제휴사에 최신 가격과 재고를 조회한다. 결과는 `CONFIRMED`, `PRICE_CHANGED`, `SOLD_OUT`, `503 PRICE_CHECK_UNAVAILABLE` 중 하나다. 조회 시점의 상태이며 객실 확보를 보장하지 않는다. |

가격은 세금·필수 수수료를 포함한 총액과 통화로 비교한다. 확인하지 못한 가격·재고는 `UNKNOWN`·`UNAVAILABLE`로 표현하고, 확인된 가격처럼 내보내지 않는다. 예약, 재고 쓰기, 결제는 범위 밖이다. 상세 계약은 [API 명세](docs/API_SPEC.md)에 있다.

## 기술 스택과 구조

- Java 21, Spring Boot 4.1 (Spring MVC), Spring Modulith, MySQL 8.4, Flyway, JPA
- 제휴사 호출: Apache HttpClient 5, Resilience4j Circuit Breaker·Bulkhead
- 캐시: Caffeine
- 관측·부하: Actuator, Micrometer, Prometheus, Grafana, k6
- 테스트: JUnit 5, Testcontainers(MySQL), WireMock, ArchUnit

단일 Gradle 프로젝트의 모듈러 모놀리스다. 의존 방향은 `detail → catalog, review, offer`만 허용하며 모듈 경계는 `ModularityTest`, `ArchitectureRulesTest`로 검증한다.

| 모듈 | 역할 |
| --- | --- |
| `detail` | HTTP 진입점. 상세 응답 조합, 요청 시한(`RequestDeadline`), 재확인 전 판매 상태 확인 |
| `catalog` | 숙소 기본 정보와 판매 상태. Caffeine 상세 캐시(원자적 로딩, 5분, 10,000건) |
| `review` | 리뷰 요약 |
| `offer` | 제휴사 객실 요금·재고 조회와 가격 재확인. 타임아웃, 연산별 Circuit Breaker, 공유 Bulkhead |

설계 결정은 [ADR](docs/adr/README.md) 6건에 정리했다.

## 개발 현황

| Phase | 내용 | 상태 |
| --- | --- | --- |
| 0 | 설계 문서, 개발 하네스, 후보 스택 기술 검증 | 완료 |
| 1 | 순차 API, 마이그레이션, 기준선(R = 110 req/s) | 완료 |
| 2 | 타임아웃, Circuit Breaker, Bulkhead와 장애·복구 비교 | 완료 |
| 3 | Caffeine 원자적 로딩, 인기 키·만료 실험 | 완료 |
| 4 | 선택 영역 병렬 조회와 순차·병렬 비교 | 완료 |
| 5 | Prometheus·Grafana 관측, 목표 조합 성능 실험과 가설 판정 | 완료 |
| 6 | 새 환경에서 Docker Compose로 기능·장애·대표 부하 재현 | 예정 |

## 실험 결과 요약

모든 실험은 앱 2 CPU / 1 GiB, MySQL 1 CPU / 1 GiB, 모의 제휴사(WireMock, 50/100/200ms 지연 등급) 조건에서 k6 고정 유입률로 3회 반복했다. p95는 평균하지 않고 회차별 값으로 판정했다.

| Phase | 실험 | 결과 |
| --- | --- | --- |
| 1 | 순차 기준선 | 무실패 규칙으로 R = 110 req/s 결정. p50 약 55ms, p99 약 205ms |
| 2 | 제휴사 2초 지연 | p95 중앙값: 기본 설정 2,055ms → 짧은 타임아웃 438ms → Circuit Breaker 7.0ms. 물리 호출은 기본 설정의 9–25%로 감소 |
| 3 | 인기 키(95% 집중) | hit rate 96.7%, 숙소 DB 로딩 96.7% 감소. 임계 경로가 제휴사라 지연은 변화 없음. 동시 만료 30건에서 원자적 로딩은 SELECT 1회(비교군 30회) |
| 4 | 순차 ↔ 병렬 | 정상 부하에서는 차이 없이 스레드·CPU만 증가. 리뷰 100ms 지연에서 병렬이 p50 −53ms, p99 −103ms. 기본값은 순차로 유지([ADR-0006](docs/adr/0006-parallel-optional-areas.md)) |
| 5 | 목표 조합 | 정상 p95 약 201ms, HTTP 성공률 100%, 유효 요금 제공률 99.84% 이상. 제휴사 지연 시 상세 p95 4.3–4.7ms. 9.5 가설 6개 모두 지지 |

Phase 5 Stress에서 안정 유입은 R이었고, 병목은 CPU·DB가 아니라 제휴사 공유 Bulkhead(12)였다. 과부하 신호는 지연이 아니라 유효 요금 제공률 하락과 `bulkhead_full` 거부로 나타났다. Spike(3R, 15초) 후에는 대기열 없이 기준 상태로 돌아왔다. 측정 조건, 무효 처리한 시도, 한계는 Phase별 실험 기록에 있다.

- [Phase 0](docs/experiments/phase0/README.md) · [Phase 1](docs/experiments/phase1/README.md) · [Phase 2](docs/experiments/phase2/README.md) · [Phase 3](docs/experiments/phase3/README.md) · [Phase 4](docs/experiments/phase4/README.md) · [Phase 5](docs/experiments/phase5/README.md)

## 실행과 검증

JDK 21과 Docker가 필요하다. 부하 실험에는 k6 v2.0.0과 Python 3을 쓴다.

```bash
scripts/verification/unit               # 단위 테스트
scripts/verification/integration        # 통합 테스트 (Testcontainers로 MySQL 실행)
scripts/verification/critical           # 핵심 회귀 테스트
python3 perf/baseline.py                # Phase 1 기준선 실험
python3 perf/performance.py             # Phase 5 성능 실험 (Prometheus·Grafana 포함)
```

Phase별 실험 기록 대조 gate(`phase1-baseline` – `phase5-performance`)도 `scripts/verification/`에 있다. 부하 실험 러너·k6 시나리오·Compose 정의는 `perf/`에 있다. Phase 5 실행 중 Grafana 대시보드는 `http://127.0.0.1:13000`(`triprush-phase5`)에서 볼 수 있다.

## 문서

| 문서 | 내용 |
| --- | --- |
| [프로젝트 기획서](PROJECT_PLAN.md) | MVP 범위, 개발 단계, 완료 기준 |
| [아키텍처](docs/ARCHITECTURE.md) | 모듈 경계와 요청 흐름 |
| [API 명세](docs/API_SPEC.md) · [제휴사 API 명세](docs/SUPPLIER_API_SPEC.md) | 상세 조회·가격 재확인 계약, 제휴사 계약 |
| [도메인 규칙](docs/DOMAIN_RULES.md) · [데이터 모델](docs/DATA_MODEL.md) | 가격·판매 상태 규칙, 스키마 |
| [장애 대응 정책](docs/RESILIENCE_POLICY.md) · [캐시 정책](docs/CACHE_POLICY.md) | 시한·서킷·Bulkhead 설정, 캐시 정책과 실험 결과 |
| [성능 계획](docs/PERFORMANCE_PLAN.md) · [테스트 전략](docs/TEST_STRATEGY.md) | 실험 설계, 회귀 테스트 계층 |

## Claude Code 개발 하네스

변경 요청은 Task로 관리하고, 실제 변경 범위와 위험도에 맞는 검사를 통과하면 완료 처리한다. Phase 완료는 Phase별 검증 gate(`unit`, `integration`, `critical`, `phaseN-*`)를 모두 통과해야 기록된다. 변경 Task 완료 후 Codex가 해당 턴의 변경분을 자동으로 리뷰해 저장한다. Claude는 같은 요청 안에서 결과를 읽고 필요한 수정을 반영한 뒤 다시 검증한다. 자세한 동작은 [하네스 운영 문서](docs/HARNESS.md#claude-턴-종료-후-codex-리뷰)에 있다.
