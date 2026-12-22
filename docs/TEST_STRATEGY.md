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
| `unit` | JUnit 태그 `integration`·`baseline`·`resilience-evidence`·`cache-evidence`·`concurrency-evidence`·`reproduction-evidence` 제외(Domain·Application·Architecture, 컨테이너 불필요). 제외하지 않은 `performance`·`performance-evidence`도 함께 실행된다. `reproduction-evidence`는 현재 코드와 재현한 커밋을 비교하므로, 새 커밋의 클론에서 unit이 이전 증거로 실패하지 않도록 `phase6-reproduction`에서만 실행한다 | Phase 1 등록 |
| `integration` | 태그 `integration`(MySQL Testcontainers, JVM 내 WireMock, MockMvc API) | Phase 1 등록 |
| `critical` | 태그 `critical`(모듈 경계, DB 계약, 금액·판단표, 캐시 우회·로컬 실패 미호출, 시한) | Phase 1 등록 |
| `phase1-baseline` | 태그 `baseline`: `docs/experiments/phase1/`의 R 탐색·기준선 3회와 원본 k6 요약 대조 | Phase 1 완료 |
| `phase2-resilience` | 태그 `resilience-evidence`: `docs/experiments/phase2/`의 비교군 1–4·Deadline 비교·회복 전이와 원본 k6 요약 대조 | Phase 2 완료 |
| `phase3-cache` | 태그 `cache`(실제 MySQL로 동일 키 로딩·실패 재로딩·다른 키·우회 SQL 수, 만료 실험 불변식)와 `cache-evidence`(`docs/experiments/phase3/`의 Hot Key OFF↔ON 3회씩·만료 기록과 원본 k6 요약 대조) | Phase 3 |
| `phase4-concurrency` | 태그 `concurrency`(실제 스레드로 병렬 조합의 겹침·영역별 실패·단계 시한 비연장·늦은 결과 폐기·큐 거부·만료 큐 작업 I/O 미시작·MDC 전달과 정리, MySQL·WireMock으로 병렬 모드 API 계약과 진행 중 호출의 시한 절단 뒤 HTTP 연결·Bulkhead·Executor·DB 연결 반환)와 `concurrency-evidence`(`docs/experiments/phase4/`의 비교군 4↔5 기록과 원본 k6 요약 대조) | Phase 4 |
| `phase5-performance` | 태그 `performance`(9.4 분모의 앱 결과 카운터)와 `performance-evidence`(`docs/experiments/phase5/`의 6개 시나리오×3회: k6·Prometheus 원본 SHA-256, 유효성 규칙, 상태별 분모, 앱 카운터 대 k6, 복구 전이, 자원 반환, Grafana 패널 쿼리, 가설 판정) | Phase 5 |
| `phase6-reproduction` | 태그 `reproduction-evidence`: `docs/experiments/phase6/reproduction.json`(새 클론·빈 Gradle 홈에서 커밋의 게이트 9개 JUnit XML, 대표 시나리오 판정의 Phase 5 일치, Compose 스택 API·장애·관측 검사 16건, 정리 상태)과 현재 코드 입력 SHA-256 일치, 포트폴리오 문서 링크 | Phase 6 |

공용 실행기 `scripts/verification/app-test-lib.sh`는 JDK 21·Docker를 확인하고 `cleanTest test -P{include,exclude}Tags=…`를 실행한 뒤 JUnit XML을 하네스에 넘긴다.

실험 러너의 측정 규칙(자원 표본 수, 무효 실행의 판정, 장애 주입 시각)은 `python3 -m unittest discover -s perf -p 'test_*.py'`로 확인한다. Docker와 k6는 필요 없다. 아직 어느 게이트에도 들어 있지 않으므로 `perf/`의 러너를 바꾸면 직접 실행한다.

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

## Phase 1 테스트

| 계층 | 테스트 |
|---|---|
| Domain Unit | `MoneyTest`(금액·통화·포함 기준 경계 25), `PriceComparisonTest` |
| Application Unit | `OfferServiceTest`(Fake 포트, 판단표·매핑 누락·예산 부족 미호출), `RequestDeadlineTest`, `StayDetailServiceTest`(필수·리뷰 예산, 과거 체크인 현지 날짜, 재확인 미호출) |
| Architecture | `ModularityTest`, `ArchitectureRulesTest` |
| Persistence Integration | `StaySchemaContractTest`(판매 상태 정확 일치·NULL·UTC 왕복), `ReviewSummaryIntegrationTest`(평점 경계·FK·PK), `StayCatalogIntegrationTest`(캐시·우회·트랜잭션 종료·연결 반환) |
| HTTP Adapter | `HttpSupplierOfferAdapterTest`(위반 픽스처 전체 거부, 상태 분류, 재시도·리다이렉트 없음, Timeout, 본문 상한 `cancel()`, 시한 소진, 연결 실패, 물리 시도 카운터) |
| API Integration | `StayApiIntegrationTest`(5.3 예시 본문, 부분 응답, 404·503, 캐시 `ACTIVE`·DB `INACTIVE` 재확인 404, 로컬 실패 제휴사 0건, 제휴사 호출 시 트랜잭션 없음·활성 연결 0, 내부 정보 비노출) |
| 성능 증거 | `Phase1BaselineEvidenceTest`(태그 `baseline`) |

서킷·Bulkhead·HALF_OPEN과 장애 비교군은 Phase 2 범위다. Phase 1 실패 회귀 확인: 판매 상태 CHECK 약화 → `integration` 실패, 재확인 조회의 캐시 경유 → 2건 실패, `INACTIVE` 재확인 허용 → 3건 실패.

## Phase 3 테스트

| 계층 | 테스트 |
|---|---|
| Cache Integration | `StayCacheLoadingIntegrationTest`(태그 `integration`·`cache`): 제어 ticker 만료 뒤 같은 키 30건 → 로더·SQL 1, `getIfPresent → put` 비교군 → 중복, 실패 30건은 값 없음·대기자 순차 재시도 후 다음 요청 재로딩, 미존재·비활성 매번 재조회, 다른 키 4개 독립·동시 로딩, 재확인 우회 SQL·통계 불변, 만료 전 낡은 상세 값 |
| Cache Experiment | `CacheExpirationExperimentTest`(태그 `integration`·`cache`): 원자적 ↔ 중복 로딩 20회 교차, 실패 계열 3회 + 복구 1회. `-PexperimentOut=<파일>`이면 회차 기록 작성 |
| 성능 증거 | `Phase3CacheEvidenceTest`(태그 `cache-evidence`) |

SQL 수는 서버 전역 `Com_select` 증분으로 센다. 측정 전 애플리케이션 풀이 최대 연결 수를 채울 때까지 기다리고(드라이버 초기화 SELECT 배제), 시작값은 100ms 간격 두 번의 값이 같을 때 잡는다(다른 캐시된 테스트 컨텍스트의 백그라운드 SELECT 배제). Phase 3 게이트 첫 실행에서 `integration`이 한 번 실패했고 12회 재실행에서 재현되지 않아 원인 후보인 이 경로를 보강했다. `performance_schema` 문장 digest 요약은 같은 문장 30건 동시 실행에서 1–3건 적게 집계돼(15회 중 7회) 쓰지 않는다.

## Phase 4 테스트

| 계층 | 테스트 |
|---|---|
| Concurrency Unit | `ParallelDetailServiceTest`(태그 `critical`·`concurrency`): 두 영역이 서로의 시작을 기다리는 래치로 실제 겹침 확인, 리뷰·제휴사 각각·동시 실패, 느린 리뷰(150ms) 동안 준비된 제휴사 결과 유지, 느린 제휴사는 제출 + 550ms에 `UNKNOWN`(리뷰 대기 100ms를 더하지 않음)·늦은 결과 폐기·스레드 반환, 큐 포화 시 해당 영역만 즉시 거부·모듈 미호출, 큐 대기 중 시한 경과 시 제거·미호출, 시한 뒤 꺼낸 작업은 `EXPIRED_BEFORE_START`, MDC 요청 ID 전달·작업 뒤 비움, 순차 모드는 요청 스레드 |
| HTTP Adapter | `HttpSupplierOfferAdapterTest` 추가분: 1ms 미만 잔여 예산은 요청 없음, 잔여 120ms < 설정 300ms면 약 120ms에 `deadline_cut`(서킷 표본 제외)·연결 반환, 잔여 ≥ 설정이면 기존 `timeout`, 본문이 예산을 넘겨 끝나면 `LATE_RESULT` |
| API Integration | `ParallelDetailApiIntegrationTest`(태그 `integration`·`critical`·`concurrency`): 병렬 모드에서 5.3 예시 본문 동일, 영역별·동시 실패, 미존재 숙소는 작업 미제출·제휴사 0건, 2초 지연 제휴사가 공급사 단계 550ms에 잘리고(설정 응답 제한 3초) 300ms 안에 HTTP 임대·Bulkhead 허용권·Executor·Hikari 반환 |
| 성능 증거 | `Phase4ConcurrencyEvidenceTest`(태그 `concurrency-evidence`) |

## 회귀 범위

각 Phase는 이전 Phase의 해당 회귀를 포함한다. Phase 1부터 스파이크 검증 중 운영 코드로 옮긴 항목은 애플리케이션 테스트로 대체하고, 남은 스파이크는 `phase0-fixtures`로 유지한다. 실행이 생략되거나 불안정하면 결과와 영향 범위를 기록한다.
