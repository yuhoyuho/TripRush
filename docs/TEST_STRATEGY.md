# Test Strategy

테스트 계층·실행 게이트·회귀 범위다. 필수 검증 목록은 PROJECT_PLAN 10절, Phase 진입 조건은 11절과 `docs/HARNESS.md`를 따른다.

## 도구

JUnit Jupiter 6.0.3(Boot BOM), AssertJ, Spring Boot Test, Testcontainers 2.0.5 MySQL(`mysql:8.4.13`), WireMock 3.13.2 standalone(JVM 내 서버), ArchUnit 1.4.2, Spring Modulith Test 2.1.3, k6 v2.0.0. 모든 버전은 잠금 파일과 SHA-256 검증 메타데이터로 고정한다.

## 계층과 실행 위치

| 계층 | 범위 | 실행 |
|---|---|---|
| Domain Unit | 금액·통화·비교·선택 조건 | 일반 CI, 변경마다 |
| Application Unit | Fake `SupplierOfferPort`, 단조 시계 시한, 호출 생략 | 일반 CI |
| Architecture | Modulith `verify()`, ArchUnit `offer` 규칙 | 일반 CI |
| Persistence Integration | Flyway·제약·UTC·프로젝션·트랜잭션 종료 | 컨테이너 CI(Testcontainers) |
| HTTP Adapter | WireMock 정상·지연·장애·계약 위반·상한 | 컨테이너 CI 또는 JVM 내 WireMock |
| API Integration | MockMvc/실서버 + MySQL + WireMock | 컨테이너 CI |
| Concurrency | 게이트·래치·제한 대기로 Bulkhead·Executor·캐시 경합 | 컨테이너 CI |
| Performance | k6 9절 시나리오 | 전용 환경, 명시 실행 |

## 게이트

| 게이트 | 내용 | 시작 |
|---|---|---|
| `phase0-fixtures` | `spikes/phase0` 전체 검증(84건). JUnit XML을 하네스가 판정, 0건·실패·Skip이면 불통과 | Phase 0 |
| `unit`, `integration`, `critical` | 애플리케이션 테스트 스크립트(`scripts/verification/<gate>`) | Phase 1에서 등록 |

## 격리 규칙

- 테스트마다 DB 행·캐시·서킷·WireMock 스텁을 초기화한다. MySQL 컨테이너는 JVM당 1개를 공유한다.
- 시간은 `LongSupplier` 단조 시계, Caffeine `ticker`, Resilience4j 대기 단축처럼 제어 가능한 시계를 우선한다. 실제 대기가 필요하면 상한이 있는 대기(`await(2, SECONDS)`)를 쓴다.
- 동시성은 시작 게이트(`CountDownLatch`)로 맞추고 고정 sleep 결과에 의존하지 않는다.
- JVM 시간대를 `Asia/Seoul`로 두어 UTC 저장 의미를 검증한다.

## §14.2 추적표

| 검증 항목 | 테스트(건수) | 상태 |
|---|---|---|
| dependencies | `DependenciesContextTest`(3), 잠금·체크섬·OSV·dependencyInsight | VALIDATED |
| module-boundary | `ModuleBoundaryTest`(7) | VALIDATED |
| mysql-jpa-flyway | `MysqlJpaFlywayTest`(7) | VALIDATED_WITH_LIMITS(ADR-0003) |
| http-client | `HttpClientLimitsTest`(10) | VALIDATED_WITH_LIMITS(ADR-0002) |
| request-deadline | `RequestDeadlineTest`(6) | VALIDATED |
| resilience-combination | `ResilienceCombinationTest`(7) | VALIDATED |
| contract-fixture-cache | `SupplierContractFixtureTest`(37), `CaffeineLoadingTest`(5) | VALIDATED |
| instrumentation | `InstrumentationTest`(2), k6 스모크 | VALIDATED_WITH_LIMITS(ADR-0005) |

## 회귀 범위

각 Phase는 이전 Phase의 해당 회귀를 포함한다. Phase 1부터 스파이크 검증 중 운영 코드로 옮긴 항목은 애플리케이션 테스트로 대체하고, 남은 스파이크는 `phase0-fixtures`로 유지한다. 실행이 생략되거나 불안정하면 결과와 영향 범위를 기록한다.
