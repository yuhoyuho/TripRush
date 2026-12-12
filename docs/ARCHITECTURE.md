# Architecture

PROJECT_PLAN 3절의 모듈 경계를 구현 단위로 확정한다. 정책의 방향과 근거는 기획서를 따르고, 이 문서는 패키지·공개 타입·트랜잭션·구조 테스트의 실행 기준을 관리한다. 버전과 실행 증거는 ADR-0001과 `docs/experiments/phase0/`에 있다.

## 배포 모델

- 단일 Gradle 프로젝트, 단일 Spring Boot 4.1.3 실행 파일, 초기 단일 인스턴스. Java 21(Temurin 21.0.10) toolchain으로 빌드한다.
- 로컬과 실험 환경은 Docker Compose로 앱·MySQL 8.4.13·WireMock 3.13.2·Prometheus·Grafana를 띄운다. 이미지 태그와 다이제스트는 ADR-0001을 따른다.
- 루트 패키지 `com.triprush`에 `TripRushApplication`을 두고 `detail`, `catalog`, `review`, `offer`를 직속 하위 패키지(모듈)로 둔다.

## 모듈과 공개 API

| 모듈 | `allowedDependencies` | 공개 타입(모듈 루트) | 내부(`internal`) |
|---|---|---|---|
| `detail` | `{"catalog", "review", "offer"}` | 없음(HTTP 진입점만 제공) | Controller, 오케스트레이션, `RequestDeadline`, 오류 변환 |
| `catalog` | `{}` | `StayCatalog`, `StaySummary`, `SaleState` | JPA Entity·Repository, Caffeine 캐시, 조회 서비스 |
| `review` | `{}` | `ReviewSummaryQuery`, `ReviewSummary` | JDBC/JPA 조회 서비스 |
| `offer` | `{}` | `OfferQuery`, `PriceCheck`, `OfferResult`, `PriceCheckResult`, `Money`, `StayConditions`, `Selection`, `OfferItem` | `application`(`OfferService`, `SupplierOfferPort`, `SupplierStayMappings`), `domain`(`PriceComparison`), `adapter/out/http`(계약 검증, HttpClient 5 Classic), `adapter/out/mapping`(CSV 고정 매핑) |

- `StayCatalog.findForDetail`은 캐시를 거치는 상세용 조회, `currentSaleState`는 캐시를 우회해 DB 프로젝션을 읽는 재확인용 조회다.
- `offer`의 공개 포트는 남은 시간을 `java.util.function.LongSupplier`(나노초)로 받는다. `detail`의 내부 타입에 의존하지 않는다.
- 공유 비즈니스 모듈(`sharedModules`)은 지정하지 않는다. 공통 유틸리티가 필요해도 비즈니스 규칙을 담지 않는다.
- 루트 `TripRushApplication`은 벽시계 `java.time.Clock` 빈만 제공한다(달력 판단·`checkedAt`). 경과 시간은 `detail`의 단조 시계(`System::nanoTime`)로 잰다.
- Phase 1 구현 위치: `src/main/java/com/triprush/{detail,catalog,review,offer}`. `detail.internal`에 `StayController`, `StayDetailService`(순차 오케스트레이션), `RequestDeadline`, `StayRequestParser`, `ApiErrorAdvice`, 진입 시각 필터가 있다.

## 트랜잭션과 외부 호출

- 각 모듈은 자기 테이블만 읽고 쓴다(`stays` → `catalog`, `stay_review_summaries` → `review`). FK는 DB 무결성 용도이며 Entity 매핑 근거가 아니다.
- 읽기 트랜잭션은 소유 모듈의 서비스 메서드(`@Transactional(readOnly = true)`) 안에서 DTO를 만들고 끝난다. `detail`은 트랜잭션을 열지 않는다. 스파이크에서 재확인 조회 후 활성 트랜잭션 없음·활성 연결 0을 확인했다.
- 제휴사 HTTP 호출은 DB 트랜잭션 밖에서 실행한다. `spring.jpa.open-in-view=false`로 요청 범위 세션을 막는다.

## 구조 테스트

| 검사 | 도구와 규칙 | Phase 0 결과 |
|---|---|---|
| 모듈 검증 | `ApplicationModules.of(TripRushApplication.class).verify()`를 일반 CI 필수 테스트로 실행 | 스파이크 구조 통과 |
| 빈 허용 목록 | `allowedDependencies = {}`인 `offer`가 `catalog` 공개 타입을 참조하면 위반 | 위반 검출 |
| 허용 목록 생략 | `@ApplicationModule`만 두면 제한이 없음 | 같은 의존이 통과(생략 금지 근거) |
| 순환 | 두 모듈 상호 참조 | `Cycle` 위반 검출 |
| 공개 경계 | 다른 모듈 `internal` 타입 참조 | `non-exposed` 위반 검출 |
| `offer` 헥사고날 | ArchUnit 1.4.2: `domain`은 Spring·Jakarta·application·adapter 금지, `application`은 adapter 금지, 공개 타입은 adapter 금지 | 통과, DTO 노출 위반 픽스처 검출 |

Phase 1 애플리케이션 테스트: `ModularityTest`(Modulith `verify()`·네 모듈), `ArchitectureRulesTest`(위 헥사고날 규칙과 `offer`·`catalog`·`review` 공개 타입의 `internal`·JPA·Spring Data·Jackson·HttpClient 비노출).

- 위반 픽스처는 테스트 소스에 있으므로 `ApplicationModules.of(root, location -> true)`로 가져온다. 기본 import 옵션은 테스트 클래스를 제외한다.
- `catalog`와 `review`에는 헥사고날 규칙을 적용하지 않는다.

## 변경 조건

모듈 의존 방향·공개 타입·소유 테이블이 바뀌면 ADR을 추가하고 이 표와 구조 테스트를 같은 변경에서 갱신한다.
