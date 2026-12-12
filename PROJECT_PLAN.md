# TripRush 프로젝트 기획서

## 1. 프로젝트 개요와 성공 기준

TripRush는 **외부 제휴사 장애에 대응할 수 있는 숙소 상품 상세 조회 및 실시간 가격·재고 검증 백엔드**다. 숙소 기본 정보, 날짜·인원별 객실 요금과 재고, 리뷰 요약을 한 응답으로 제공한다. 제휴사 장애 시 부분 응답을 제공하고, 고객이 고른 객실은 로컬 판매 상태를 확인한 뒤 제휴사의 최신 가격과 재고를 조회한다. G마켓 Product Detail & Travel Engineering 지원용 포트폴리오로 기획했다. [G마켓 채용 공고 링크](https://careers.gmarket.com/job_posting/NnRAxoGm)

프로젝트의 완료 증거는 코드, 자동화된 회귀 테스트, 동일한 조건에서 반복 가능한 실험 결과다. 외부 장애 격리, 숙소 정보 캐싱, 동시성 제어와 병렬 조회의 효과를 관측 지표로 검증한다. 모듈 경계와 데이터 모델을 코드로 검증하고, 가설과 실측을 구분하며 효과가 작거나 비용이 늘어난 경우도 기록한다.

## 2. 구현 범위

| 우선순위 | 범위 | 완료 증거 |
|---|---|---|
| MVP | 숙소 상세 통합 조회와 날짜·인원별 객실 요금·재고 조회 | 정상·품절·부분 응답 및 필수 데이터 실패에 대한 API 계약 테스트 |
| MVP | 로컬 판매 상태 확인 후 객실 가격·재고 재확인 | 판매 상태, 제휴사 미호출, 변경·품절·확인 실패 판단에 대한 회귀 테스트 |
| MVP | 외부 장애 격리·복구와 기본 정보 캐싱 | 지연·5xx·복구·캐시 만료를 제어한 재현 절차와 테스트 |
| MVP | 순차·병렬 조회 비교, 성능 측정 및 운영 지표 | 기준선, 개별 변경 비교군, 대시보드, 재현 가능한 결과 보고서 |
| 후속 | 운영자 API | 숙소 수정 커밋 이후 캐시 무효화. 혜택 등록·수정은 운영자 기능 확장 시 함께 검토 |
| 선택 실험 | Virtual Thread 또는 Redis 비교 | 현재 방식의 병목이나 다중 인스턴스 일관성 요구가 확인될 때 비교 |

할인율·정상가·특가 판매 기간, 쿠폰·프로모션, 실제 예약 확정, 재고 차감·홀드, 결제, 회원 시스템, 실제 제휴사 연동은 MVP 범위 밖이다. `CONFIRMED`는 조회 시점의 제휴사 가격·재고 검증 결과다. 조회 이후 가격과 재고는 바뀔 수 있으며 가격 보장, 객실 확보, 예약 확정은 제공 범위에 포함되지 않는다.

## 3. 시스템 아키텍처

**Modular Monolith**를 단일 Gradle 프로젝트, 단일 Spring Boot 배포 단위, 초기 단일 애플리케이션 인스턴스로 운영한다. Java 21, Spring MVC, MySQL, Spring Data JPA, Flyway, Caffeine, RestClient, WireMock, Resilience4j, Docker Compose, Actuator·Micrometer·Prometheus·Grafana, k6를 유지한다. Spring Modulith와 ArchUnit은 경계 검증에 사용하고, Testcontainers는 실제 MySQL 통합 테스트에만 사용한다.

| 모듈 | 내부 구조 | 선택 근거와 비용 |
|---|---|---|
| `detail` | Application Orchestration | 상세와 가격 재확인 HTTP 진입점을 소유한다. 상세는 영역별 상태를 조합하고, 재확인은 캐시를 우회해 로컬 판매 가능 상태를 확인한 뒤 `offer`를 호출한다. |
| `catalog` | Layered | PK 기반 숙소 조회와 캐시가 중심이다. 조회 서비스와 JPA Repository로 구현하고, 영속성 변경 비용은 모듈 내부에서 감수한다. |
| `review` | Layered | 리뷰 요약 한 건을 조회한다. 단순 조회에 별도 Port 비용을 들이지 않고, 영속성 검증은 실제 MySQL 통합 테스트로 수행한다. |
| `offer` | Hexagonal | 제휴사 계약과 가격 검증 규칙이 독립적으로 바뀔 수 있다. Port와 변환 코드가 늘어나는 대신 외부 기술 없이 가격 규칙을 검증할 수 있다. |

```mermaid
flowchart LR
    Client["클라이언트 · k6"] -->|"GET 상세 / POST 가격 재확인"| Detail
    subgraph App["Java · Spring Boot 단일 인스턴스"]
        Detail["detail · 상세 조합 / 판매 상태 확인"]
        Catalog["catalog · 숙소 정보"]
        Review["review · 리뷰 요약"]
        Offer["offer · 객실 조회 / 가격 재확인"]
        Cache["Caffeine · 숙소 기본 정보"]
        Detail -->|"공개 API · 상세 캐시 / 재확인 DB 직조회"| Catalog
        Detail -->|"공개 API"| Review
        Detail -->|"공개 API"| Offer
        Catalog --> Cache
    end
    Catalog --> DB[("MySQL")]
    Review --> DB
    Offer -->|"RestClient"| Supplier["WireMock · 모의 제휴사"]
    Metrics["Prometheus"] -->|"Actuator 지표 수집"| App
    Dashboard["Grafana"] --> Metrics
```

### 3.1 모듈 경계

- `detail → catalog, review, offer`만 허용한다. `catalog`, `review`, `offer` 사이에는 비즈니스 모듈 의존성을 두지 않는다. 변경이 필요하면 호출 방향, 데이터 소유권, 대안 및 영향 범위를 ADR에 남긴다.
- 모듈 루트의 공개 API와 값 타입으로 동기 통신한다. 다른 모듈의 `internal`, Repository, Entity와 제휴사 DTO를 참조하지 않는다. 공유 패키지에는 비즈니스 규칙을 모으지 않는다. 순환 의존성은 금지하고, 도메인 이벤트는 실제 비동기 소비자가 생길 때 검토한다.
- 각 모듈이 자기 테이블을 읽고 쓴다. FK는 DB 무결성만 보장하며 다른 모듈 Entity 매핑이나 직접 조회를 허용하는 근거가 되지 않는다. 읽기 트랜잭션은 소유 모듈 내부에서 DTO를 구성하고 종료한다. `detail`은 두 요청 전체에 걸친 트랜잭션을 열지 않으며, 제휴사 HTTP 호출은 DB 트랜잭션 밖에서 실행한다.
- `StayCatalog`는 상세용 기본 정보 조회와 재확인용 현재 판매 상태·숙소 시간대 조회를 공개한다. 재확인용 조회는 `catalog` 내부에서 캐시를 우회한다. `detail`이 조회 결과에 따라 제휴사 호출 여부를 결정하고, `offer`에는 검증을 통과한 선택 조건을 전달한다. `offer`가 `catalog`를 호출하는 경로는 모듈 경계 검증에서 금지한다.

### 3.2 offer의 Ports & Adapters

```text
src/main/java/.../triprush/
├── TripRushApplication.java
├── detail/internal/               # 상세·재확인 Controller, 오케스트레이션, RequestDeadline
├── catalog/
│   ├── StayCatalog.java           # 상세 기본 정보 및 캐시 우회 판매 상태 조회
│   └── internal/                  # Layered 조회, JPA, Caffeine
├── review/
│   ├── ReviewSummaryQuery.java    # 모듈 공개 조회 API
│   └── internal/                  # Layered 조회, JPA
└── offer/
    ├── OfferQuery.java            # 공개 객실 조회 Inbound Port
    ├── PriceCheck.java            # 공개 가격 재확인 Inbound Port
    ├── OfferResult.java           # 객실 조회 공개 결과
    ├── PriceCheckResult.java      # 재확인 공개 결과
    └── internal/
        ├── application/          # 공개 포트를 구현하는 Application Service, SupplierOfferPort
        ├── domain/               # 가격, 선택 조건, 검증 결과와 비교 규칙
        └── adapter/out/http/      # 제휴사 DTO, RestClient, 변환, 복원력 처리
```

`OfferQuery`와 `PriceCheck`는 `detail`이 동기 호출하는 공개 Inbound Port다. 요청과 결과는 `offer`의 공개 값 타입으로 표현하고, 재확인 요청에는 `stayId`, 선택 조건, 비교용 `displayedPrice`를 전달한다. 두 포트는 작업의 남은 예산을 읽는 계약을 받는다(6.1절). Application Service가 `SupplierOfferPort`에 조회를 요청하고, 순수 Java 도메인이 비교 가능한 가격과 선택 조건을 판단한다. Outbound Adapter가 Port를 구현하고 제휴사 DTO를 내부 값 타입으로 변환한다. HTTP 상태와 공개 오류 변환은 `detail`이 맡고 제휴사 HTTP와 복원력 기술은 `offer` 안에 둔다.

### 3.3 자동 구조 검증

Spring Modulith `ApplicationModules.of(TripRushApplication.class).verify()`를 일반 CI의 필수 테스트로 실행한다. `detail`은 `allowedDependencies = {"catalog", "review", "offer"}`로 지정한다. 나머지 세 모듈은 `allowedDependencies = {}`를 명시하고 비즈니스 공유 모듈(`sharedModules`)은 지정하지 않는다. 2.1.3 소스에서 생략은 특수 기본값을 사용해 명시적 허용 목록 제한을 해제하고, 빈 배열은 명시 허용 항목 0개를 뜻한다. 공유 모듈은 제한 목록에 별도로 합쳐진다. Phase 0에서 실제 버전으로 확인하고, 일반 CI에서 공개 경계 침범, 허용되지 않은 의존성(특히 `offer → catalog`), 순환 의존성을 각각 검출한다. [Spring Modulith 구조 검증](https://docs.spring.io/spring-modulith/reference/2.1/verification.html) · [2.1.3 허용 목록 소스](https://github.com/spring-projects/spring-modulith/blob/2.1.3/spring-modulith-api/src/main/java/org/springframework/modulith/ApplicationModule.java)

ArchUnit은 초기 테스트부터 `offer`에 적용한다. `domain`은 외부 프레임워크·인프라·Application에 의존할 수 없고, `application`은 Adapter를 참조할 수 없다. 공개 타입의 매개변수·반환 타입과 제네릭을 검사해 제휴사 DTO 노출을 막는다. `catalog`와 `review`에는 이 헥사고날 규칙을 적용하지 않는다.

## 4. 논리 데이터 모델

### 4.1 확정 모델

| 테이블과 소유권 | 주요 컬럼과 제약 | 조회 및 인덱스 근거 |
|---|---|---|
| `stays` · `catalog` | `id BIGINT AUTO_INCREMENT PRIMARY KEY`(signed, 앱 정책상 1 이상), `name VARCHAR(200) NOT NULL`, `description TEXT NOT NULL`, `sale_status VARCHAR(16) NOT NULL CHECK (ACTIVE 또는 INACTIVE)`, `time_zone VARCHAR(64) NOT NULL`, `created_at DATETIME(6) NOT NULL`, `updated_at DATETIME(6) NOT NULL` | `id` 단건 조회로 PK를 사용한다. 이름은 고유하지 않고 상세 흐름에는 판매 상태 단독 인덱스가 필요하지 않다. |
| `stay_review_summaries` · `review` | `stay_id BIGINT` PK 및 `stays.id` FK, `review_count BIGINT NOT NULL` 및 `review_count >= 0`, `average_rating DECIMAL(3,2) NULL`, `updated_at DATETIME(6) NOT NULL`. 리뷰가 0이면 평점은 NULL, 리뷰가 1건 이상이면 평점은 필수이며 1.00~5.00 | 숙소별 최대 한 행을 PK로 보장하고 PK 인덱스로 조회한다. FK 삭제는 제한한다. 평점 CHECK에는 `IS NOT NULL`을 명시해 SQL의 NULL 평가로 제약을 우회하지 않게 한다. |

```mermaid
erDiagram
    STAYS ||--o| STAY_REVIEW_SUMMARIES : "has"
    STAYS {
        bigint id PK
        varchar name
        text description
        varchar sale_status
        varchar time_zone
        datetime created_at
        datetime updated_at
    }
    STAY_REVIEW_SUMMARIES {
        bigint stay_id PK, FK
        bigint review_count
        decimal average_rating
        datetime updated_at
    }
```

MySQL 8.4는 `AUTO_INCREMENT` 열을 `CHECK`에서 참조할 수 없다. `stays.id`의 양수 정책은 새 행의 ID를 DB에서 생성하고, 외부 경로에서는 양의 signed 64비트 값만 허용하며, 명시 ID가 필요한 시드는 양수만 받아 검증하는 방식으로 유지한다. 명시적으로 쓴 0의 동작은 SQL 모드에 따라 달라지므로 생성 요청에 0을 사용하지 않는다. 후속 직접 적재가 생기면 적재 검증도 같은 정책을 적용한다. 판매 상태 `CHECK`는 기본 collation과 무관하게 두 리터럴과 정확히 일치하는 값만 받아야 한다. 바이너리 비교의 적용을 후보 DDL에서 확인하고, 소문자·후행 공백과 리뷰 제약을 DB 경계값에 포함한다. [MySQL CHECK 제약](https://dev.mysql.com/doc/refman/8.4/en/create-table-check-constraints.html) · [MySQL AUTO_INCREMENT](https://dev.mysql.com/doc/refman/8.4/en/example-auto-increment.html) · [MySQL 바이너리 비교](https://dev.mysql.com/doc/refman/8.4/en/cast-functions.html)

### 4.2 검토 중인 확장 모델

MVP는 `offer`가 소유한 고정 테스트 픽스처로 `stayId → supplierStayId`를 해석한다. 두 ID는 별도 값으로 사용하고 서로 변환 가능한 형식이라고 가정하지 않는다. 미등록 매핑은 `offer`의 조회 불가로 처리하고 제휴사를 호출하지 않는다. 이 방식은 단일 제휴사 시뮬레이션에서 쿼리·운영 비용이 작지만 매핑 변경에 픽스처 교체가 필요하다.

운영 중 매핑 변경, 복수 제휴사, 매핑 이력 관리가 필요해지면 `offer` 소유 `supplier_stay_mappings`를 검토한다. 후보 컬럼은 `stay_id BIGINT NOT NULL FK`, `supplier_code VARCHAR(32) NOT NULL`, `supplier_stay_id VARCHAR(128) NOT NULL`, `updated_at DATETIME(6) NOT NULL`이다. 복합 PK `(stay_id, supplier_code)`는 내부 숙소별 제휴사 매핑 한 건과 조회를 보장한다. `UNIQUE (supplier_code, supplier_stay_id)`는 제휴사 숙소의 중복 연결을 막는다. `offer` 내부의 영속성 Adapter가 매핑을 조회하고 트랜잭션을 끝낸 후 HTTP 호출을 실행한다. DB FK를 사용해도 모듈 API 의존성은 추가하지 않는다. 복수 제휴사인 경우 숙소별 제휴사 선택 정책을 별도로 설계한다.

```mermaid
erDiagram
    STAYS ||--o{ SUPPLIER_STAY_MAPPINGS : "candidate"
    STAYS {
        bigint id PK
    }
    SUPPLIER_STAY_MAPPINGS {
        bigint stay_id PK, FK
        varchar supplier_code PK
        varchar supplier_stay_id
        datetime updated_at
    }
```

### 4.3 공통 데이터 정책과 픽스처

- 외부 숙소·객실·요금제 ID는 대소문자를 보존하는 불투명 문자열이다. API 계약에서 길이와 허용 형식을 제한하고, 매핑 테이블을 도입할 때도 DB의 비교 규칙이 그 의미와 일치하도록 정한다.
- 숙박 기간은 숙소 현지 달력의 `LocalDate` 구간 `[checkIn, checkOut)`다. 일시 값은 Java `Instant`와 UTC 기준 `DATETIME(6)`로 관리하고, JDBC 세션·변환 테스트로 왕복 의미를 확인한다. 숙소 시간대는 유효한 IANA ID를 사용한다. 테스트는 기준 시각과 시간대를 고정한다.
- 금액은 문자열에서 생성한 `BigDecimal`과 5.4절의 지원 통화로 표현한다. 전체 숙박 기간 세금·필수 수수료 포함 총액을 사용한다. 통화별 소수 자릿수를 초과하는 유효 소수 부분은 검증 오류로 처리하며, 비교를 위해 반올림하거나 환전하지 않는다. MySQL에 요금·재고·예약 테이블을 만들지 않는다. [Java 21 BigDecimal](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/math/BigDecimal.html)
- Flyway로 스키마를 적용하고, 통합 테스트의 경계값 픽스처와 부하 테스트의 대량 시드를 별도로 관리한다. 고정 seed, 숙소 ID 집합, 리뷰 유무, 판매 상태, 제휴사 매핑 및 지연 시퀀스를 기록한다. 성능 실험의 기본 데이터는 활성 숙소 20,000건, 그중 리뷰 요약 16,000건으로 시작한다. 비활성·미등록·품절 데이터는 별도 검증 픽스처로 둔다.

## 5. 비즈니스 정책 및 API 계약

### 5.1 숙소 상세 조회

`GET /stays/{stayId}/detail?checkIn=2026-12-20&checkOut=2026-12-22&guests=2`

| 입력 | 타입과 필수 여부 | 검증 |
|---|---|---|
| `stayId` | 경로, 양의 64비트 정수, 필수 | 형식 오류·범위 초과는 `400` |
| `checkIn`, `checkOut` | 쿼리, ISO `YYYY-MM-DD`, 모두 필수 | 유효한 달력 날짜, `checkOut > checkIn`. 숙소 시간대 기준 오늘 이전의 체크인은 `400` |
| `guests` | 쿼리, 정수, 필수 | 1~8명. 숙박 기간은 1~30박이며 두 상한은 5.4절과 공통 적용 |

선택 파라미터 없이 시작한다. 날짜 형식·순서·기간·인원 범위는 숙소 조회 전 검증하고, 과거 체크인 여부는 판매 가능한 숙소의 현지 날짜로 확인한다. 숙소가 없거나 `INACTIVE`이면 `404 STAY_NOT_FOUND`로 끝내고 리뷰·제휴사를 조회하지 않는다. 숙소 조회 실패 또는 필수 조회 예산 소진은 `503 STAY_DATA_UNAVAILABLE`이다.

| 영역과 상태 | 의미 |
|---|---|
| `offers.AVAILABLE` | 동일 조건에 유효한 요금과 판매 가능한 재고를 확인했다. |
| `offers.SOLD_OUT` | 계약에 명시된 정상 응답에서 판매 가능한 객실이 없음을 확인했다. 품절은 정상 조회다. |
| `offers.UNKNOWN` | 통신 장애, 제휴사 계약 위반, 내부 매핑 누락, 차단 또는 시간 예산 소진으로 재고 상태를 판단하지 못했다. |
| `reviews.AVAILABLE` | 1건 이상의 리뷰 요약이 존재한다. |
| `reviews.EMPTY` | 정상 조회했으나 행이 없거나 리뷰 수가 0이다. 평점은 `null`이다. |
| `reviews.UNAVAILABLE` | 리뷰 조회에 실패했거나 예산 내 결과를 받지 못했다. 리뷰 수와 평점은 `null`이다. |

필수 숙소 조회와 요청 검증이 성공하면 선택 영역의 결과를 조합해 HTTP `200`으로 응답한다. `partial`은 `offers.UNKNOWN` 또는 `reviews.UNAVAILABLE`이 하나라도 있으면 `true`다. `offers.UNKNOWN`에서는 가격을 반환하지 않고 가격에 의존하는 다음 단계 진행을 제한한다. 품절·리뷰 없음은 `partial` 사유에 포함하지 않는다. `offers.items`에는 현재 판매 가능으로 확인된 객실·요금제와 총액만 넣는다. 남은 객실의 정확한 수량은 계약 범위 밖이며, 재고는 조회 상태와 판매 가능 여부로 표현한다.

### 5.2 가격 재확인

`POST /stays/{stayId}/price-check` · `detail` HTTP 진입점

경로 `stayId`와 본문 `roomId`, `rateId`, `checkIn`, `checkOut`, `guests`, `displayedPrice`가 필수다. `displayedPrice`에는 문자열 `amount`, `currency`, `basis`가 들어간다. 날짜·인원은 5.1절, 객실·요금제 ID와 가격 표현은 5.4절을 따른다. `displayedPrice`는 가격 비교에 쓰는 사용자 입력이며 서버 발행 가격의 증명으로 사용하지 않는다. 서명 토큰과 가격 검증 이력은 MVP 범위 밖이다.

`detail`은 형식과 범위를 먼저 검증하고, `catalog` 공개 API로 현재 판매 상태와 시간대를 DB에서 조회한다. 해당 조회는 상세 캐시와 그 로더를 우회한다. 숙소가 `ACTIVE`이고 현지 날짜 기준 과거 체크인이 아니며 제휴사 작업에 남은 예산이 있으면 `offer.PriceCheck`를 호출한다. 로컬 조회 트랜잭션은 DTO를 만든 뒤 끝나며 판매 상태 잠금은 외부 호출까지 유지하지 않는다. 로컬 상태 조회 직후 판매가 중지될 수 있으므로 이 결과는 로컬 DB를 읽은 시점과 제휴사 응답 시점을 각각 반영한다.

비교 대상은 **동일 숙소·객실·요금제·숙박 기간·인원·통화·세금/필수 수수료 포함 기준**의 전체 숙박 총액이다. MVP `basis`는 `TOTAL_INCL_TAX_FEES`만 허용한다. `BigDecimal.compareTo`가 0인 두 금액은 같으므로 `240000`과 `240000.00`은 동일 금액이다. 통화나 가격 기준이 다르면 금액 비교를 중단한다.

| 조건 | 외부 계약과 처리 |
|---|---|
| 조건과 총액 일치 | `200 CONFIRMED`. 확인 시점과 최신 총액을 반환한다. |
| 조건 일치, 총액 상승·하락 | `200 PRICE_CHANGED`. 최신 총액과 `direction`(`INCREASED` 또는 `DECREASED`)을 반환하고 고객의 재확인을 요구한다. |
| 동일 선택에 대한 정상 품절 또는 삭제된 요금제 | `200 SOLD_OUT`. `reason`은 `NO_INVENTORY` 또는 `RATE_REMOVED`. 제휴사가 해당 선택에 대해 계약상 명시한 경우에만 적용한다. |
| 입력 형식·범위 위반 또는 로컬 현지 날짜 기준 과거 체크인 | `400 INVALID_REQUEST`. 제휴사를 호출하지 않는다. |
| 로컬 숙소 미존재 또는 `INACTIVE` | `404 STAY_NOT_FOUND`. 두 상태는 같은 오류로 반환하며 제휴사를 호출하지 않는다. |
| 로컬 DB 조회 실패 또는 필수 조회 예산 소진 | `503 STAY_DATA_UNAVAILABLE`. 제휴사를 호출하지 않는다. |
| 모의 제휴사가 같은 조건을 명시적으로 거부 | `400 INVALID_SELECTION`. 5.4절의 응답 계약에 부합해야 하며 서킷 표본에서 제외한다. |
| 제휴사 본문의 조건 불일치, 미지원 통화·포함 기준 위반, 비정상 JSON, 필수 데이터 누락 등 계약 위반 | `503 UNAVAILABLE`, 오류 코드 `PRICE_CHECK_UNAVAILABLE`. |
| 유효한 제휴사 응답의 통화와 사용자가 보낸 지원 통화가 다름 | `503 UNAVAILABLE`, 오류 코드 `PRICE_CHECK_UNAVAILABLE`. 가격 비교 단계에서 처리하고 제휴사 응답 자체는 성공으로 기록한다. |
| 타임아웃·5xx·429·서킷 차단·Bulkhead 거부·매핑 누락·제휴사 작업 예산 소진 | `503 UNAVAILABLE`, 오류 코드 `PRICE_CHECK_UNAVAILABLE`. 최신 가격과 가용 여부를 제공하지 않는다. |

재확인 결과는 캐싱하지 않는다. 매핑·시한·호출 허가를 통과한 작업은 제휴사에서 최신 정보를 조회한다. `checkedAt`은 `200`에서 제휴사 응답 검증을 마친 UTC 시각을 반환하며 가격 유효기간을 나타내지 않는다. 정상 품절에는 `currentPrice`를 반환하지 않고, 오류 응답에는 `checkedAt`이나 `currentPrice`를 반환하지 않는다.

### 5.3 응답 예시

성공과 부분 응답은 영역 상태로 해석한다. 오류는 안정적인 `code`와 필요한 경우 필드명을 사용한다. 원본 제휴사 메시지, 예외 세부 정보, 스택 트레이스, 민감한 설정은 응답에 포함하지 않는다.

**정상 상세 조회 · 200**

```json
{"stay":{"id":42,"name":"TripRush Hotel","description":"도심 숙소","timeZone":"Asia/Seoul"},"offers":{"status":"AVAILABLE","items":[{"roomId":"room-1","rateId":"rate-1","price":{"amount":"240000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}}]},"reviews":{"status":"AVAILABLE","count":12,"averageRating":4.50},"partial":false}
```

**정상 품절, 리뷰 없음 · 200**

```json
{"stay":{"id":42,"name":"TripRush Hotel","description":"도심 숙소","timeZone":"Asia/Seoul"},"offers":{"status":"SOLD_OUT","items":[]},"reviews":{"status":"EMPTY","count":0,"averageRating":null},"partial":false}
```

**제휴사 장애 · 200**

```json
{"stay":{"id":42,"name":"TripRush Hotel","description":"도심 숙소","timeZone":"Asia/Seoul"},"offers":{"status":"UNKNOWN","items":[]},"reviews":{"status":"AVAILABLE","count":12,"averageRating":4.50},"partial":true}
```

**리뷰 조회 실패 · 200**

```json
{"stay":{"id":42,"name":"TripRush Hotel","description":"도심 숙소","timeZone":"Asia/Seoul"},"offers":{"status":"AVAILABLE","items":[{"roomId":"room-1","rateId":"rate-1","price":{"amount":"240000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}}]},"reviews":{"status":"UNAVAILABLE","count":null,"averageRating":null},"partial":true}
```

**제휴사와 리뷰 동시 실패 · 200**

```json
{"stay":{"id":42,"name":"TripRush Hotel","description":"도심 숙소","timeZone":"Asia/Seoul"},"offers":{"status":"UNKNOWN","items":[]},"reviews":{"status":"UNAVAILABLE","count":null,"averageRating":null},"partial":true}
```

**가격 재확인 성공 · 200**

```json
{"status":"CONFIRMED","checkedAt":"2026-12-08T09:00:00Z","currentPrice":{"amount":"240000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}}
```

**가격 변경 · 200**

```json
{"status":"PRICE_CHANGED","direction":"INCREASED","checkedAt":"2026-12-08T09:00:00Z","currentPrice":{"amount":"255000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}}
```

**가격 확인 불가 · 503**

```json
{"status":"UNAVAILABLE","code":"PRICE_CHECK_UNAVAILABLE"}
```

**가격 재확인에서 요금제 판매 종료 · 200**

```json
{"status":"SOLD_OUT","reason":"RATE_REMOVED","checkedAt":"2026-12-08T09:00:00Z"}
```

**입력 검증 실패 · 400**

```json
{"code":"INVALID_REQUEST","violations":[{"field":"checkOut","code":"MUST_BE_AFTER_CHECK_IN"}]}
```

**오류 계약이 확인된 객실·요금제 선택 · 400**

```json
{"code":"INVALID_SELECTION"}
```

**숙소 미존재 또는 판매 중지 · 두 API 공통 404**

```json
{"code":"STAY_NOT_FOUND"}
```

**필수 숙소 조회 실패 또는 예산 소진 · 두 API 공통 503**

```json
{"code":"STAY_DATA_UNAVAILABLE"}
```

### 5.4 모의 제휴사 API 계약

아래 계약은 TripRush가 WireMock에 정의하는 시뮬레이션이다. 제휴사 숙소와 현지 시간대는 픽스처로 고정하고, 경계 테스트에는 기준 시각을 고정한다. 공개 API의 숫자 `stayId` 대신 4.2절의 매핑으로 얻은 문자열 `supplierStayId`를 사용한다. [WireMock 장애·지연 주입](https://wiremock.org/docs/simulating-faults/)

| 작업 | HTTP 요청 | 필수 요청 필드 |
|---|---|---|
| 날짜·인원별 객실 요금과 재고 조회 | `GET /supplier/v1/stays/{supplierStayId}/offers` | 경로 `supplierStayId`, 쿼리 `checkIn`, `checkOut`, `guests` |
| 선택 객실·요금제 재확인 | `POST /supplier/v1/stays/{supplierStayId}/price-check` | 경로 `supplierStayId`, JSON 본문 `roomId`, `rateId`, `checkIn`, `checkOut`, `guests` |

- ID는 대소문자를 구분하는 1~128자 문자열이고 `[A-Za-z0-9_-]{1,128}`에 일치해야 한다. 날짜는 네 자리 연도(0001~9999)의 유효한 ISO `YYYY-MM-DD`, 기간은 현지 달력 기준 1~30박, 인원은 정수 1~8명이다. 체크인은 해당 숙소 현지 날짜의 오늘부터 허용한다. 요청에 선택 필드는 없으며 `displayedPrice`는 제휴사에 보내지 않는다.
- 재확인 요청 본문, 성공 본문, 명시적인 선택 오류 본문은 UTF-8의 `application/json` 객체다. 모든 `200`은 `supplierStayId`, `checkIn`, `checkOut`, `guests`, `status`가 필수다. 재확인 `200`과 명시적인 선택 오류 `400`은 요청의 `roomId`, `rateId`도 필수로 되돌린다. 식별자와 숙박 조건은 요청과 정확히 일치해야 한다.
- `price`가 있으면 문자열 필드 `amount`, `currency`, `basis`가 모두 필요하다. `basis`는 `TOTAL_INCL_TAX_FEES` 한 가지로, 전체 숙박 기간 세금·필수 수수료 포함 총액이다. 지원 통화는 MVP 픽스처의 `KRW`(유효 소수 0자리), `USD`(2자리)다. 통화는 대문자 그대로 비교한다.
- `amount`는 `(0|[1-9][0-9]{0,11})(\.[0-9]{1,6})?` 전체 일치, 최대 19자, 값은 0 초과다. 통화별 제한까지 적용한 최대값은 `999999999999` KRW, `999999999999.99` USD다. 후행 소수 0은 문자열 길이·자릿수 한도 안에서 허용한다. 따라서 KRW `240000.00`은 유효하고 `240000.01`은 오류다. 음수, 0원, JSON 숫자 타입, 공백, 부호, 지수 표기, 선행 0, 미지원 통화 및 포함 기준 위반은 거부한다. 같은 규칙을 공개 입력 `displayedPrice`에 적용하되 위반 시 `400 INVALID_REQUEST`로 처리한다.

| 응답 | 스키마와 상태 정책 |
|---|---|
| 객실 조회 `200 AVAILABLE` | 공통 필드와 필수 `rooms` 배열. 객실은 `roomId`, `rates`가 필수다. 요금제는 `rateId`와 boolean `available`이 필수다. `available=true`에는 `price`가 필수이고, `false`에는 `price` 필드를 생략한다. 최소 한 개의 판매 가능한 요금제가 있어야 한다. |
| 객실 조회 `200 NO_INVENTORY` | 공통 필드와 필수 `rooms` 배열. 빈 배열 또는 모든 요금제가 품절인 유효한 배열을 허용한다. 유효한 응답이면 공개 `SOLD_OUT`이다. `AVAILABLE`에 섞인 정상 품절 객실·요금제는 공개 `items`에서 제외한다. |
| 재확인 `200 AVAILABLE` | 공통 필드, 선택 ID 두 개, `available=true`, `price` 필수. 도메인이 최신 가격을 비교한다. |
| 재확인 `200 NO_INVENTORY / RATE_REMOVED` | 공통 필드, 선택 ID 두 개, `available=false` 필수. `price`는 생략한다. `RATE_REMOVED`는 제휴사 픽스처가 과거에 존재한 해당 선택의 판매 종료를 알고 있을 때만 사용한다. 두 상태 모두 공개 `SOLD_OUT`과 해당 `reason`으로 처리한다. |
| 재확인 `400 INVALID_SELECTION` | JSON `code=INVALID_SELECTION`, 요청 숙소·객실·요금제 ID와 날짜·인원 필수. 잘못된 선택 조합 또는 제휴사 계약상 거부된 숙박 조건을 명시한다. 계약을 충족할 때만 공개 `400 INVALID_SELECTION`과 서킷 표본 제외를 적용한다. |
| 그 밖의 상태·오류 | 모의 API 오류 픽스처는 형식 오류 `400 INVALID_REQUEST`, 미등록 숙소 `404 SUPPLIER_STAY_NOT_FOUND`, 과부하 `429 RATE_LIMITED`, 서버 장애 `503 SUPPLIER_ERROR`를 사용한다. 오류 코드를 제공하는 본문은 JSON `code` 문자열을 쓴다. 계약에 없는 `2xx/3xx`, 그 외 `4xx`(`401/403`, 일반 `404` 포함), `429`, `5xx`, 통신 실패 및 Timeout은 제휴사 실패다. 이들 실패는 본문이 비어 있거나 코드가 달라도 같은 분류를 적용한다. 자동 리다이렉트와 재실행은 비활성화한다. |

객실은 최대 32개, 요금제는 객실당 1~16개이자 전체 최대 512개다. 한 응답의 `roomId`는 유일해야 하고 `rateId`는 같은 객실 안에서 유일해야 한다. 응답 본문은 압축 해제 후 최대 256 KiB다. 어댑터는 파싱 전에 상한을 적용하고, `Content-Length`가 비어 있거나 압축·청크로 전송되는 경우에도 읽은 본문 크기를 직접 검사한다. 상한 초과를 검출하면 남은 본문을 버퍼링하거나 파싱하지 않고 읽기를 중단하고 연결을 정리하는 경로를 검증한다. 5xx 등 상태만으로 실패가 확정되면 본문 해석 없이 자원을 정리할 수 있다.

본문 검증이 필요한 상태에서 필수 필드의 누락·`null`, 타입 오류, 비정상 JSON, 중복 JSON 키·객실·요금제, 요청 조건 불일치 및 상한 초과는 응답 전체의 계약 위반이다. 정의되지 않은 필드는 본문 제한 내에서 무시하되 위반을 보정하는 값으로 사용하지 않는다. 정상 객실 사이에 하나라도 잘못된 객실이나 가격이 섞이면 전부 폐기하고, 상세는 `UNKNOWN`, 재확인은 `503 PRICE_CHECK_UNAVAILABLE`로 처리한다. 가격이 없는 정상 품절은 계약에 따라 성공으로 기록한다.

**모의 객실 조회 · 200**

```json
{"status":"AVAILABLE","supplierStayId":"supplier-stay-42","checkIn":"2026-12-20","checkOut":"2026-12-22","guests":2,"rooms":[{"roomId":"room-1","rates":[{"rateId":"rate-1","available":true,"price":{"amount":"240000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}},{"rateId":"rate-2","available":false}]}]}
```

**모의 재확인에서 요금제 판매 종료 · 200**

```json
{"status":"RATE_REMOVED","supplierStayId":"supplier-stay-42","roomId":"room-1","rateId":"rate-1","checkIn":"2026-12-20","checkOut":"2026-12-22","guests":2,"available":false}
```

## 6. 장애 대응

### 6.1 응답 시간 예산

정상 상세 API p95 ≤ 500ms, 제휴사 장애 상세 API p95 ≤ 1,000ms는 9절의 기준 부하에서 검토할 **실험 가설**이다. 아래는 목표 요청 프로파일의 초기 배분이다. 이 값들은 9.3절의 실험용 설정과 구분하며, 풀·드라이버 설정에 그대로 대입하지 않는다.

| 요청 처리 구간 | 초기 배분 | 포함 범위 |
|---|---:|---|
| 숙소 기본 정보 | 200ms | 캐시 대기·로딩, DB 연결 획득, 쿼리 및 결과 변환 |
| 리뷰 요약 | 150ms | DB 연결 획득, 쿼리 및 결과 변환 |
| 제휴사 호출 | 550ms | 제출 이후 실행 대기·HTTP 풀 획득·연결·읽기·본문 검증과 변환. HTTP 후보값은 9.3절 참조 |
| 애플리케이션 여유 | 100ms | 요청 파싱·검증 및 응답 조합·직렬화. 선택 작업 시작 시 목표 여유를 남긴다. |
| 상세의 전체 Deadline | 1,000ms | 목표 애플리케이션 응답 예산 |
| 가격 재확인의 전체 Deadline | 850ms | 캐시를 우회하는 필수 판매 상태·시간대 조회 200ms, 제휴사 550ms, 애플리케이션 여유 100ms. 리뷰 조회를 실행하지 않으며 상세 p95의 표본에도 포함하지 않는다. |

`detail`은 애플리케이션 요청 진입 시점(본문 파싱·업무 검증 전)에 불변 `RequestDeadline`을 한 번 만든다. 경과 시간은 `System.nanoTime()` 차이로 계산하고, 남은 시간은 `max(0, 전체 예산 - 경과 시간)`으로 구한다. 달력 검증과 `checkedAt`에는 별도의 벽시계를 사용한다. 네트워크 왕복과 애플리케이션 진입 전의 대기는 클라이언트 측 지연에 포함될 수 있다. [Java 21 System.nanoTime](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/System.html#nanoTime())

단계는 호출·제출 시점에 시작한다. 해당 작업의 결과 채택 시한은 **단계 시작 + 단계 예산**과 **전체 Deadline - 응답 여유** 중 빠른 시각이다. 작업 시작·Executor 제출·큐에서 실행 전·제휴사 호출 직전에 남은 시간을 다시 확인한다. 예산이 소진됐거나 확인된 최소 실행 단위를 수용할 수 없으면 새 작업을 시작하지 않는다. 병렬 작업은 동일한 전체 Deadline을 공유하며 큐 대기로 새 예산을 받지 않는다. 상세의 각 선택 영역은 자기 예산 안에 얻은 결과만 사용한다. `offer`에는 작업의 남은 나노초를 실행 시점마다 읽는 표준 Java 계약(`LongSupplier` 후보)을 전달해 `detail`의 내부 타입에 의존하지 않게 한다.

| 책임 | 적용 범위와 실패·정리 정책 |
|---|---|
| Connection Pool Acquisition Timeout | HTTP 연결 풀에서 임대 슬롯을 기다리는 시간. 풀 포화 주입으로 설정과 임대 대기를 검증한다. |
| Connection Timeout | 새 HTTP 연결을 여는 시간. 이미 임대한 연결의 재사용과 구분한다. DNS, TLS 핸드셰이크, 프록시 CONNECT의 적용 범위는 선택 구현의 설정과 실측으로 확인한다. |
| Read/Response Timeout | 응답 도착과 읽기 정체 제한. 헤더 지연·느린 본문·분할 전송을 각각 검증한다. 본문 전체 소비·검증을 포함한 경과 시간은 작업 채택 시한으로 별도 판정한다. |
| DB Connection Acquisition Timeout | HikariCP에서 연결을 기다리는 풀 설정. 문서상 `connectionTimeout` 최소값은 250ms이므로 200ms·150ms 논리 예산으로 설정하지 않는다. 새 DB 연결·소켓 통신 제한은 Connector/J 설정에서 검증한다. |
| DB Query Timeout | DB 실행 제한과 JDBC 취소를 검증한다. JDBC `Statement.setQueryTimeout`은 초 단위이며, Connector/J 소켓 제한이나 JPA 쿼리 힌트와 의미가 다르다. 하위 밀리초 예산이나 서버 쿼리 종료를 보장하는 값으로 간주하지 않는다. |
| Executor Queue Waiting Time | 제출부터 실행까지의 경과 시간. 큐 가득 참은 해당 작업의 거부다. 만료·취소된 미시작 작업은 제거 가능한 경우 제거하고, 꺼내더라도 I/O 전에 만료를 확인한다. |
| Overall Request Deadline | 필수·선택 작업의 시작과 결과 채택에 적용한다. 필수 숙소 조회에 실패하거나 시한 안에 결과가 없으면 `503 STAY_DATA_UNAVAILABLE`로 끝내고 하위 조회를 시작하지 않는다. 상세 선택 영역은 `offers.UNKNOWN` 또는 `reviews.UNAVAILABLE`, 재확인의 제휴사 영역은 `503 PRICE_CHECK_UNAVAILABLE`로 처리한다. |
| Resource Cleanup | 실제 작업이 자기 자원을 닫고 반환할 책임을 진다. HTTP 본문 소비 또는 중단·닫기와 풀 반환 또는 폐기, DB 결과·문장·트랜잭션 종료 및 연결 반환, Bulkhead 허용권 반환을 관측한다. 응답 반환과 각 정리 완료 시각을 따로 기록한다. |

하위 timeout을 요청별로 설정할 수 있는 경로는 설정 상한과 적용 시점의 남은 시간을 비교해 더 짧은 유효 제한을 사용한다. 단위 변환 후 0이 무한 대기로 해석될 수 있으므로 지원되는 양의 최소값보다 예산이 작으면 새 작업을 생략한다. 동적 설정이나 취소를 확인하지 못한 경로는 유한한 고정 I/O 제한과 결과 대기 상한을 사용한다. 공유 풀 설정을 요청마다 덮어쓰지 않는다. 동기 작업이 응답 스레드를 막는 경로에는 제한된 실행 자원에서 작업을 수행하고 결과 대기를 시한으로 제한하는 방식을 Phase 0에서 우선 검증한다. 순차 비교군은 한 요청에서 한 작업씩 실행해 같은 대기 정책을 적용한다. 구현 방식과 자원 상한은 14절의 진입 조건에서 확정한다.

단계별 타임아웃의 합은 전체 요청의 응답 시간 상한을 보장하지 않는다. `Future` 취소나 논리 시한 초과 역시 진행 중인 블로킹 I/O를 즉시 멈추게 하지 않는다. 시한 뒤 결과는 응답에서 버리되, 시작한 물리 작업은 별도로 끝까지 계측한다. 클라이언트·JDBC 취소 경로를 채택하려면 실제 I/O 종료와 연결 반환을 확인해야 한다. [Spring HTTP 요청 팩토리](https://docs.spring.io/spring-framework/docs/7.0.x/javadoc-api/org/springframework/http/client/HttpComponentsClientHttpRequestFactory.html) · [HikariCP 설정](https://github.com/brettwooldridge/HikariCP?tab=readme-ov-file#frequently-used) · [Connector/J 네트워크 설정](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-networking.html) · [JDBC Statement](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html#setQueryTimeout(int)) · [Java 21 CompletableFuture](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html#cancel(boolean))

### 6.2 Circuit Breaker

Resilience4j Circuit Breaker는 반복 실패나 느린 제휴사 호출 이후 새 호출을 줄인다. 열린 서킷이 신규 호출 허가를 거부하면 HTTP 클라이언트에 진입하지 않는다. OPEN 전환 전에 허가되어 진행 중인 작업은 기존 작업으로 계측한다. 개별 호출 타임아웃과 동시 호출 상한은 각각 HTTP 클라이언트와 Bulkhead의 책임이다.

| 설정 | 실험 초기값 |
|---|---|
| `slidingWindowType`, `slidingWindowSize` | `COUNT_BASED`, 20 |
| `minimumNumberOfCalls` | 10 |
| `failureRateThreshold` | 50% |
| `slowCallDurationThreshold`, `slowCallRateThreshold` | 400ms, 50% |
| `waitDurationInOpenState` | 10초 |
| `permittedNumberOfCallsInHalfOpenState` | 3 |
| 자동 OPEN → HALF_OPEN 전환, Retry | 초기 비활성화. OPEN 대기 후 새 유입 요청으로 시험 호출 시작 |

설정 이름과 상태 동작은 공식 가이드와 14절의 `v2.4.0` 후보 소스를 참고했다. 10건은 COUNT_BASED 창 20건 이하이고 400ms는 외부 호출 목표 예산 550ms보다 짧아, 타임아웃 전의 느린 성공도 관측할 수 있다. Phase 0에서 실제 버전의 조합 동작을 확인하고, Phase 2의 구성·전이 테스트에서 적용값과 HALF_OPEN 표본을 검증한다. [Resilience4j CircuitBreaker](https://resilience4j.readme.io/docs/circuitbreaker) · [Resilience4j v2.4.0 설정 소스](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-circuitbreaker/src/main/java/io/github/resilience4j/circuitbreaker/CircuitBreakerConfig.java)

| 호출 결과 | 기록과 반환 정책 |
|---|---|
| 정상 응답, 정상 품절, 확인된 요금제 삭제 | 성공 표본으로 기록하며 실패 건수에서는 제외한다. 느린 정상 응답은 slow-call 기준에 따라 별도로 기록한다. |
| HTTP 풀 획득·연결·응답 타임아웃, 연결 실패, `5xx` | HTTP 클라이언트 진입 후 실패로 기록한다. 풀 획득 실패는 실제 제휴사 도달 건수와 구분한다. |
| `429` | 제휴사 과부하 신호로 실패 기록, 같은 요청 안에서 재시도하지 않는다. |
| 계약에 명시된 선택 오류 `4xx` | 입력 거부로 분류하고 성공·실패 표본에서 제외한다. |
| `401/403`, 의미가 확인되지 않은 `4xx`, 잘못된 응답·필수 데이터 누락 | 연동 오류로 실패 기록한다. 실제 품절·사용자 입력 오류로 변환하지 않는다. |
| 서킷 차단, Bulkhead 거부, 호출 전 매핑 누락·예산 부족 | 실제 제휴사 호출 결과와 분리한다. 서킷 성공·실패 표본에 포함하지 않는다. |
| 응답 조합의 논리 시한이 진행 중인 제휴사 작업보다 먼저 끝남 | 조합에는 시한 초과를 기록한다. 서킷은 물리 작업의 실제 결과를 한 번 기록한다. 클라이언트 I/O 타임아웃은 실패이고, 단순 결과 대기 종료로 가짜 실패를 추가하지 않는다. |

객실 조회와 가격 재확인은 동일 제휴사를 쓰되 초기 서킷은 작업별로 분리한다. 상세 조회 트래픽이 가격 재확인까지 차단하는 위험을 줄이는 대신 표본이 두 곳으로 나뉜다. 저빈도 가격 재확인은 최소 호출 수에 늦게 도달할 수 있으므로 타임아웃과 공유 동시 호출 제한으로 보호한다. 복구 테스트는 작업별로 충분한 요청을 주입해 OPEN 동안 호출이 차단되고, 대기 종료 후 HALF_OPEN 시험 호출이 성공하면 CLOSED로, 다시 장애가 나면 OPEN으로 돌아가는지 확인한다.

### 6.3 Bulkhead, Fallback, Retry

`SemaphoreBulkhead`는 호출 스레드를 유지하면서 동시 실행을 제한한다. `ThreadPoolBulkhead`는 별도 스레드와 제한된 큐를 제공하지만 큐 대기와 취소 관리가 추가된다. Spring MVC·동기 RestClient의 초기 방식은 **제휴사별 공유 SemaphoreBulkhead, 대기 0**이다. 조회와 재확인이 공유 상한을 쓰는 동안 재확인 거부율도 관측하고, 필요하면 전체 상한을 유지하며 작업별 할당을 검토한다.

동시 실행 상한은 제휴사 처리량, HTTP 제휴사 경로의 풀 크기, Tomcat 작업 스레드에서 확보할 여유 중 가장 작은 제약으로 산정한다. 가령 제휴사 경로 풀 20개, 공급사 안전 동시성 12개, 애플리케이션에서 공급사에 배정 가능한 작업 16개인 환경이라면 초기 상한 후보는 12다. 실제 값은 Phase 2 기록으로 확정한다. [Resilience4j Bulkhead](https://resilience4j.readme.io/docs/bulkhead)

`Circuit Breaker → Semaphore Bulkhead` 순서를 검토했다. `v2.4.0` 소스의 `ignoreExceptions` 경로는 표본을 남기지 않고 `releasePermission()`을 호출한다. 이 호출은 현재 상태에 위임하며 HALF_OPEN에서는 허용 수를 증가시킨다. 호출이 허용된 시점과 거부를 정리하는 시점 사이에 서킷 전이가 끼면 같은 상태의 허용권으로 반환된다고 가정할 수 없다. Bulkhead 거부에서 이 경로 자체를 제거하기 위해 다음 순서를 기본 설계로 채택하고 Phase 0에서 실제 해석 버전으로 검증한다. [v2.4.0 상태 머신](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-circuitbreaker/src/main/java/io/github/resilience4j/circuitbreaker/internal/CircuitBreakerStateMachine.java) · [v2.4.0 SemaphoreBulkhead](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-bulkhead/src/main/java/io/github/resilience4j/bulkhead/internal/SemaphoreBulkhead.java)

`Supplier Adapter 사전 확인 → Semaphore Bulkhead → Circuit Breaker → HTTP Client → Response Contract Validation`

1. 매핑과 남은 예산을 확인한다. 미시작 경로는 공급사 표본을 만들지 않는다. Bulkhead의 대기 없는 획득이 거부되면 브레이커에 진입하지 않고 종료한다. HALF_OPEN 시험 허용권과 표본 수는 그대로다.
2. 허용권을 가진 작업이 남은 예산을 다시 확인하고 Circuit Breaker에서 호출 허가를 얻는다. OPEN 차단은 HTTP 클라이언트를 실행하지 않는다. OPEN 대기 종료 후 허가된 시험 호출만 진행한다. Bulkhead가 이미 가득 찼을 때는 먼저 거부로 기록될 수 있다. Bulkhead가 허용했지만 서킷이 차단한 경우 획득한 Bulkhead 허용권을 즉시 반환한다.
3. 서킷 허가 후 물리 호출 시작 직전 시한을 다시 확인한다. 그 사이 만료됐으면 전송하지 않고 사전 예산 소진 예외로 정리한다. HTTP 결과와 본문 전체를 검증한 뒤 6.2절에 따라 기록한다. `200`의 계약 위반도 실패다. 공급사 계약에 맞는 명시적 선택 오류와 서킷 허가 후 사전 예산 소진은 `ignoreExceptions`로 제외한다. `recordException`의 거짓 판정만으로는 성공 기록을 피할 수 없다. 무시 예외의 허용권을 이중 반환하지 않는다. 반환과 상태 전이가 겹치는 경로도 별도로 시험하며 이상이 있으면 선택 버전이나 예외 처리 경계를 확정하기 전에 조정한다. [v2.4.0 CircuitBreaker Decorator](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-circuitbreaker/src/main/java/io/github/resilience4j/circuitbreaker/CircuitBreaker.java)
4. 실제 작업 스레드가 종료 경로에서 HTTP 자원을 반환 또는 폐기하고, 제한된 본문 검증·서킷 기록을 마친 뒤 `finally`에 해당하는 경계에서 Bulkhead 허용권을 정확히 한 번 반환한다. 호출자 측 응답 시간 초과는 이 정리와 독립적으로 처리한다. Fallback은 동기 완료·예외 기록 바깥에서 공개 상태로 변환한다. 시한으로 먼저 응답하는 경우에도 실제 작업의 서킷 기록과 정리는 작업 경계에서 수행한다.

애노테이션은 공통 구성을 짧게 선언할 수 있고 Spring의 횡단 관심사 계측과 연결하기 쉽다. 적용 순서, 프록시 경계, 예외·Fallback 경로를 확인하려면 실제 Aspect 구성이 필요하다. Programmatic Decorator는 Adapter 한 곳에서 중첩 순서와 소유권을 드러내고 테스트에서 관측하기 쉽지만 등록·예외 매핑·계측을 명시해야 한다. 이 흐름은 Spring 스타터에 의존하는 대신 Resilience4j Core와 Programmatic Decorator를 우선 적용한다. Phase 0에서 문서의 순서가 실제 라이브러리 동작과 충돌하면 호출 차단·표본·자원 불변식을 만족하는 대안과 근거를 ADR에 남긴다.

Timeout, Timeout + Circuit Breaker, Timeout + Circuit Breaker + Bulkhead를 같은 장애 부하에서 비교한다. 응답 p95뿐 아니라 HTTP 커넥션·스레드 점유, 실제 제휴사 호출, 차단과 거부 이후의 비즈니스 성공률을 기록한다. 숙소 기본 정보가 없으면 상세 조합을 중단한다. 제휴사와 리뷰의 Fallback은 각각 독립적으로 적용한다. 확인되지 않은 가격이나 재고는 내려주지 않는다. Retry는 초기 비활성화하고, 남은 시간 예산·호출 증폭·제휴사 정책을 포함한 실험 근거가 생길 때 검토한다.

## 7. Caffeine 캐싱과 동시 로딩

| 정책 | MVP 기준 |
|---|---|
| 대상과 key | `catalog`의 조회 가능한 숙소 기본 정보 DTO, `stayId` 한 개를 key로 사용한다. 객실 요금·재고와 리뷰는 초기 캐시 대상에서 제외한다. |
| 가격 재확인 | `catalog`의 재확인 전용 조회는 Caffeine 읽기·쓰기와 로딩을 우회한다. 새 읽기 경계에서 DB의 판매 상태·시간대를 투영해 실제 SQL 실행을 검증한다. |
| TTL·용량·통계 | `expireAfterWrite` 5분, `maximumSize` 10,000, 통계 활성화를 실험 초기값으로 둔다. 유효 힙과 실제 DTO 크기·재조회 분포를 측정해 조정한다. |
| 로딩 | DB 조회를 `Cache.get(key, loader)`로 감싸 단일 캐시 인스턴스에서 동일 키의 성공 계산과 삽입을 원자적으로 수행한다. 미존재·실패·만료 이후의 재로딩은 별개다. 동일 키 로더 대기 시간도 조회 예산에 포함하고, 호출자가 응답을 포기한 뒤에도 진행 중인 로더의 종료는 별도 관측한다. 다른 키의 동시 로딩 수는 DB 자원 한도와 함께 관찰한다. |
| 예외·미존재 | 조회 실패나 없는 숙소·비활성 숙소는 캐싱하지 않는다. 실패한 로딩은 값을 남기지 않으며 다음 요청에서 재조회한다. 동일 키에 실패가 연속되면 재시도성 로딩이 발생할 수 있으므로 성공 로딩과 별도로 측정한다. |
| 무효화·일관성 | MVP는 읽기 전용이며 테스트 시드 변경은 실행 전 캐시를 비운다. 운영자 수정 기능에서 DB 커밋 후 해당 키를 무효화한다. 롤백 시 기존 캐시를 유지하고, 수정 전에 시작한 조회가 커밋 후 낡은 값을 다시 채우는 경쟁을 테스트한다. 재삽입이 가능하면 동일 키의 로딩과 무효화를 직렬화하거나 버전 검증을 추가하고, 확보 가능한 신선도와 비용을 기록한다. |

동일 키 만료 직후 동시에 들어온 요청을 게이트로 맞추고 DB 조회를 지연시켜 중복 조회를 드러낸다. `getIfPresent → DB 조회 → put` 비교군과 원자적 로딩을 동일 조건으로 비교한다. p95·p99, DB 실제 조회 수, hit/miss/eviction, 동시에 진행된 로딩과 최대 동시 로딩 수를 기록한다. 통계상 캐시 miss 횟수와 실제 DB 로딩 횟수는 의미가 다르므로 각각 관측한다. 짧은 TTL이나 제어 가능한 시계를 쓰는 만료 실험은 기본 5분 정책과 구분해 기록한다. [Caffeine 캐시 로딩](https://github.com/ben-manes/caffeine/wiki/Population)

## 8. 병렬 조회 전략

숙소 존재·판매 상태를 먼저 확인하고 독립적인 객실·리뷰 조회를 실행한다. **순차 조회**를 기능과 성능의 기준선으로 유지하고, **`CompletableFuture`와 제한된 전용 Executor**를 사용한 병렬 조회를 MVP에서 비교한다. 각 작업의 I/O는 동기로 유지하며, 순차군은 6.1절의 응답 대기 정책 아래 한 작업씩 수행한다. 효과가 충분하면 기본으로 전환하고, 자원 비용이나 오류가 늘면 순차 실행을 유지한 근거를 기록한다. 병렬화는 대기 시간을 겹치므로 상세 임계 경로를 줄일 수 있다. 제휴사 HTTP 호출이나 DB 쿼리 자체의 처리 시간이 단축되지는 않는다.

- Executor의 작업 스레드와 큐를 제한한다. 제휴사 작업과 리뷰 작업의 실행 자원을 분리해 지연 제휴사가 리뷰 실행 자원을 독점하지 않게 한다. 큐 대기는 요청 예산에 포함하며, 초과·거부 시 해당 영역만 실패 처리한다. 전용 Executor 크기는 DB·HTTP 경로별 풀과 MVC 요청 스레드의 여유에 맞춰 정한다.
- 두 작업에 같은 `RequestDeadline`을 전달하고 각 제출 시점부터 6.1절의 단계 시한을 적용한다. 조합기는 먼저 완료한 작업의 결과를 보존하며, 대기 순서로 다른 작업의 시한을 연장하지 않는다. 시한 이후 도착한 결과는 버린다. 미시작 작업의 생략, 진행 중 호출의 클라이언트 제한, 작업·커넥션·허용권 반환을 각각 검증한다.
- 요청 ID 및 관측 컨텍스트를 작업에 명시적으로 전달하고 종료 후 지운다. 스레드에 묶인 DB 트랜잭션이나 Entity를 전달하지 않는다. 각 조회는 자체 DB 경계를 유지한다. 병렬 실행에서도 제휴사 공유 Bulkhead와 HTTP 풀 상한을 동일하게 적용한다.
- Java 21 Virtual Thread는 별도 선택 실험이다. 같은 자원 상한에서 대기 비용·처리량 변화를 검증하며, JDBC/HTTP 풀과 제휴사 동시 호출 제한은 유지한다. WebFlux는 MVP 범위 밖이다. [Java 21 Virtual Threads](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)

## 9. 성능 실험과 관측성

### 9.1 공통 실험 프로토콜

- 로컬 Compose에서 앱·MySQL·WireMock의 이미지/버전과 CPU·메모리 제한·힙·스레드·풀 크기를 고정한다. 초기 환경 후보는 앱 2 vCPU/1GiB, MySQL 1 vCPU/1GiB, WireMock 1 vCPU/512MiB다. 호스트 자원이 부족하면 실제 값을 먼저 확정하고 전체 비교군에 동일하게 적용한다. k6 자원을 별도로 확보하며 공용 호스트에서는 호스트 부하와 부하 생성기의 CPU를 같이 관측한다.
- 표의 공통 데이터는 4.3절의 숙소 20,000건·리뷰 요약 16,000건이다. 정상 성능 워크로드는 판매 가능한 숙소와 객실을 사용한다. 1 iteration에 상세 API 한 요청을 보내고, 가격 재확인은 별도의 가용성·복구 시나리오로 실행한다. 동일한 ID 순서, 날짜·인원, 가상 사용자 설정과 WireMock 규칙을 비교군에서 재사용한다. 정상 제휴사 지연은 50/100/200ms를 80/15/5% 비율로 결정적으로 배치하는 초기 프로파일을 사용한다.
- `R`은 Phase 1 예비 실험에서 정하는 기준 유입률이다. 예비 실험은 10 req/s부터 시작해 단계마다 10 req/s를 올리고, 생성기 드롭이나 자원 포화가 나타나기 전 안정 구간을 선택한다. 지속적인 대기열 증가 또는 풀 포화가 보이면 그 전 단계로 돌아간다. 잠정 `R`이 목표를 통과했다는 뜻은 아니며 사용한 값을 결과에 기록한다. 측정 시작 전 유입률이 고정됐는지 확인한다. [Grafana k6 고정 요청 유입률 실행기](https://grafana.com/docs/k6/latest/using-k6/scenarios/executors/constant-arrival-rate/)
- 기본은 실험군별 워밍업 60초, 측정 180초, 3회 반복이다. 표에 적힌 예외를 우선한다. 실험군 순서를 교차해 시간대·호스트 변동을 줄이고, 캐시 워밍·초기 상태·서킷 상태를 실험 목적에 맞게 재설정한다. 워밍업을 결과에서 분리하고 각 실행의 수치와 중앙값·범위를 남긴다. p95끼리 단순 평균해 전체 p95로 부르지 않는다.
- 결과마다 커밋, 환경, 데이터 seed·규모, 지연·오류 주입 시각, 설정, 목표·실제 유입률, 원시 k6/관측 결과를 기록한다. 정상과 장애 실험 결과는 분리한다. 생성기 한계로 목표 유입률을 달성하지 못한 결과는 목표 비교에서 제외하고 원인을 남긴다. Stress·Spike의 드롭 자체는 한계 관측값으로 기록한다.

### 9.2 실험 시나리오와 판단 기준

모든 행은 9.1절의 데이터·통제 조건·워밍업·측정 시간·반복 횟수를 따른다. 변경 변수와 다른 실행 조건은 표에 명시한다. 지표 이름과 분모는 9.4절을 따른다.

| 실험 | 목적·가설 / 독립 변수 | 요청 패턴 및 시간 | 지표와 판단 |
|---|---|---|---|
| Baseline Test | 순차 조회의 비용을 분해 / 변경 없음, 기준 설정 고정 | 전체 활성 숙소 균등, `R` | p50/p95/p99·처리량·DB/제휴사 호출·스레드/풀. 계약 오류 및 드롭 없이 요청 경로별 기준치를 얻으면 유효하다. |
| Normal Load Test | 정상 부하에서 설정별 효과 검증 / 9.3절에서 한 설정만 교체 | 균등 요청, `R` | 상세 p95·HTTP 성공률·요금 확인/제공률·드롭. 9.5절 목표 및 기존 계약과 비교한다. |
| Stress Test | 최대치보다 먼저 포화되는 자원 식별 / 단계별 유입률 | 균등 요청, `R → 1.5R → 2R`, 각 60초 | 처리량·대기열·CPU·풀·드롭. 포화 원인과 직전 안정 단계를 짚고 부하 제거 후 작업이 해소돼야 한다. 목표를 넘겨도 용량 보장으로 해석하지 않는다. |
| Spike Test | 급증에도 대기열과 응답 상태가 통제되는지 확인 / 순간 유입률 | 균등 요청, `R` 60초 → `3R` 15초 → `R` 105초 | p99·오류/부분 응답·거부·스레드·드롭. 예외가 계약대로 반환되고 마지막 60초에 대기열이 초기 범위로 복귀해야 한다. |
| Hot Key Test | 인기 키 캐시가 DB 읽기를 줄이는지 확인 / Caffeine 유무 | 요청의 95%를 동일 숙소로, 나머지 균등, `R` | p95/p99·hit rate·DB 조회·eviction. DB 조회가 감소하며 p95, 오류율 악화 여부를 기록한다. hit rate 초기 가설은 ≥90%다. |
| Cache Expiration Test | 동시 만료에서 로딩 중복을 줄이는지 확인 / 로딩 방식 | 공통 데이터에서 인기 숙소 1건, 캐시를 채운 뒤 제어된 만료 직후 30요청 동시 시작. 매 회 준비 포함 최대 30초 | 로딩 최대 동시 수·DB 조회·p95/p99·miss/eviction. DB 성공 조건에서 원자적 로딩이 해당 만료 구간의 DB 재조회 1회로 수렴하고 응답 계약을 유지해야 한다. |
| Supplier Latency Test | 지연 격리가 자원 점유를 줄이는지 확인 / 복원력 설정 또는 지연 프로파일을 한 번에 하나씩 변경 | `R`, 측정 시작 후 제휴사 응답을 2초 고정 지연으로 변경 | 장애 p95·부분/요금 성공률·풀과 스레드·차단/거부. 9.5절 장애 p95 가설을 보고, 잘못된 요금이 없으며 차단·거부 원인이 분리되어야 한다. |
| Supplier Failure Test | 장애 응답 분류와 차단 효과 검증 / 100% 5xx 또는 별도 실행에서 429·계약 위반 | `R`, 실패 유형 하나씩 180초 | 비교군별 제휴사 통계, `UNKNOWN`/`503 UNAVAILABLE`, 차단 수. 장애에서 품절을 반환하지 않고, 열린 작업의 실제 호출 건수가 줄어야 한다. |
| Recovery Test | 회복·재장애 전이를 검증 / 제휴사 장애 상태를 시간에 따라 전환 | 180초 측정 중 장애 60초 → 정상 60초 → 장애 60초. 조회와 재확인은 각각 `R`에서 시험하고, 공유 Bulkhead 비교는 합계 `R`에서 두 작업을 80:20으로 섞어 별도 실행한다. | CLOSED/OPEN/HALF_OPEN, 시험·차단 호출 수, 복구까지 걸린 시간 및 작업별 Bulkhead 거부. 정상 시험 호출 후 CLOSED, 재장애 후 OPEN을 확인한다. |
| Parallel Query Test | 객실·리뷰 대기 겹침의 효과 검증 / 순차와 제한 Executor, 선택적으로 Virtual Thread | 정상 `R`과 별개의 지연 `R`, 캐시·타임아웃·Bulkhead 고정 | p95/p99, Executor/DB/HTTP 대기, 부분 응답, 잔여 작업. 계약·격리를 유지하고 반복 실행에서 지연 감소가 변동 폭을 넘어야 기본 전환을 검토한다. |

동시성·장애 계약은 별도의 결정적 통합 테스트에서도 검증한다. 실험상 목표 미달이면 병목 또는 가설 기각으로 기록한다. 응답 데이터 오류, 영구적 큐 적체, 재현할 수 없는 결과는 Phase 통과로 처리하지 않는다.

### 9.3 비교군

| 비교군 | HTTP 제한 | Circuit Breaker | Bulkhead | 실행 방식 | 전체 Deadline |
|---|---|---|---|---|---|
| 1. 순차 안전 기준선 | 안전 프로파일 | OFF | OFF | 순차 | 공통 실험 프로파일 |
| 2. 목표 Timeout | 목표 HTTP 프로파일 | OFF | OFF | 순차 | 공통 실험 프로파일 |
| 3. Timeout + Circuit Breaker | 목표 HTTP 프로파일 | ON | OFF | 순차 | 공통 실험 프로파일 |
| 4. Timeout + Circuit Breaker + Bulkhead | 목표 HTTP 프로파일 | ON | ON | 순차 | 공통 실험 프로파일 |
| 5. 최종 병렬 조회 구조 | 목표 HTTP 프로파일 | ON | ON | 상세의 객실·리뷰만 병렬. 가격 재확인은 순차 | 공통 실험 프로파일 |

1~5는 캐시 OFF, DB 제한, 단계 예산, HTTP/DB 풀 크기, 지연·실패 패턴, 재시도 OFF, 유입률, 앱·부하 생성기 자원을 고정한다. 결과 대기와 타임아웃의 구현 경계도 동일하게 사용한다. 병렬군은 8절의 실행 자원으로 객실과 리뷰를 동시에 제출하며 순차군은 같은 작업 제한에서 한 번에 하나를 실행한다. 공유 Bulkhead를 포함하는 비교군에서 초기 허용 수를 고정하고, 서킷과 큐의 시작 상태는 9.1절의 절차에 따라 초기화한다.

| 프로파일과 추가 비교 | 설정 또는 통제 조건 |
|---|---|
| 안전 HTTP 제한 | 초기 후보는 풀 임대 100ms, 연결 200ms, 응답·읽기 3초. 비교군 1에도 유한한 DB·HTTP·요청 제한을 둔다. |
| 목표 HTTP 제한 | 초기 후보는 풀 임대 25ms, 연결 50ms, 응답·읽기 425ms. 1 ↔ 2는 HTTP 제한 묶음만 바꾸고, 개별 제한의 기여를 해석하려면 하나씩 바꾼 추가 실험을 사용한다. |
| 공통 실험 Deadline | 상세·재확인 모두 전체 5초, 제휴사 단계 4초를 초기 후보로 사용한다. 필수 숙소 200ms, 리뷰 150ms, 응답 여유 100ms를 고정한다. 제휴사 안전 프로파일이 목적한 지연을 전체 Deadline이나 단계 시한에 먼저 잘리는 경우 개별 제한 효과로 해석하지 않고, 양쪽 공통 설정을 조정해 다시 비교한다. |
| 전체 Deadline의 효과 | 같은 비교군에서 HTTP·DB 제한과 단계 예산(제휴사 4초 포함)을 고정하고 전체 Deadline만 5초 ↔ 상세 1,000ms / 재확인 850ms로 변경한다. HTTP 제한 효과와 별개의 결과다. 요청별 하위 제한을 자동으로 줄이는 옵션은 1~5 및 이 비교에서 동일하게 고정값 모드를 사용한다. |
| 목표 조합 | 선택한 구조에 6.1절 목표 전체·단계 예산과 캐시 후보값을 적용한 조합을 별도 검증한다. 초기 기준선과 비교하되 전체 조합 결과로 기록한다. |
| Caffeine OFF ↔ ON | 정상 복원력 설정과 순차 조회를 고정한다. 캐시 사용만 변경한다. |
| 중복 로딩 ↔ 원자적 로딩 | 캐시 크기, TTL, 만료 경계와 동시 요청을 고정한다. 로딩 방식만 바꾼다. |
| 선택적 Virtual Thread | 병렬 조건과 자원 상한을 유지하고 실행 방식과 함께 바뀐 자원 비용을 기록한다. |

k6 요청 제한은 모든 비교군의 애플리케이션 Deadline과 예상 네트워크·응답 여유보다 길게 같은 값으로 고정한다. 실제 HTTP·DB 설정과 만료 원인을 확인한 뒤 비교군을 승인한다. HTTP 타임아웃을 완전히 제거하는 실험이 꼭 필요하면 격리된 로컬 WireMock에서만 수행한다. 제휴사 응답 지연 상한 2초, 최대 동시 요청 10건, 전체 실행 30초, 종료 유예 5초를 초기 안전값으로 둔다. 안전 상한을 넘기거나 요청이 유예 내 정리되지 않으면 실행을 중단하고 로컬 자원을 정리한 뒤 다음 실험을 시작한다.

### 9.4 지표와 수집 방법

| 범주 | 지표, 의미와 분모 | 수집 계획 |
|---|---|---|
| 부하 생성 | 목표 iterations/s, 실제 시작 iterations/s, 완료 HTTP req/s, Dropped Iterations, 활성 VU. 드롭은 계획한 iteration 중 실행을 시작하지 못한 건수 | k6 executor·기본 지표. 시작 수는 시나리오 계측으로 확인하고 완료 수와 분리 |
| 상세 API 지연 | 클라이언트 왕복 p50/p95/p99와 서버 처리 지연. 지연 표본의 HTTP 상태 범위를 표시하고, 타임아웃은 실패 건으로 별도 기록 | k6, Actuator/Micrometer 히스토그램. 경로 템플릿 단위 |
| HTTP 성공/실패율 | 2xx / 실제 시작 요청. 실패는 비2xx·네트워크 오류·클라이언트 타임아웃 / 실제 시작 요청. 드롭은 별도 | k6. 상세와 가격 재확인을 분리하고 정상 부하와 의도된 오류 시나리오도 분리 |
| 부분 응답률 | `partial=true`인 상세 200 / 상세 200. 정상 품절·리뷰 없음은 부분 응답 사유에서 제외 | k6 응답 체크와 앱 카운터 |
| 요금 상태 확인율 | 상세 `AVAILABLE` 또는 정상 `SOLD_OUT` / 요금 조회가 기대되는 상세 요청. 조회 미시작·HTTP 실패·차단도 분모에 포함 | k6 픽스처로 유효하고 판매 중인 숙소·요청을 분류. 시작 요청을 기준으로 계산 |
| 유효 요금 제공률 | 상세 `AVAILABLE`이며 유효한 요금 존재 / 요금 조회가 기대되는 상세 요청. 정상 품절은 분모에 포함하고 별도 집계 | k6 계약 체크. 9.5절의 99% 가설은 판매 가능으로 고정한 정상 픽스처에서 적용 |
| 가격 재확인 | `CONFIRMED`, `PRICE_CHANGED`, `SOLD_OUT`, `PRICE_CHECK_UNAVAILABLE`, `STAY_NOT_FOUND`, `STAY_DATA_UNAVAILABLE` 및 입력/전송 오류의 건수. 비율은 시작한 재확인 요청을 분모로 사용 | k6, 앱 결과 카운터 |
| 제휴사 | 물리적 HTTP 시도 건수(HTTP 클라이언트 진입 기준, 풀 획득 실패 포함), 호출 시간, timeout, 제휴사 오류율(전송·5xx·429·응답 계약 위반 등 실패 시도 / 완료된 물리적 시도). WireMock 도달, 브레이커 상태·차단·표본 수, Bulkhead 실행·거부는 별도 | Adapter의 HTTP 타이머/카운터, Resilience4j 계측, WireMock 요청 로그로 도달 건수 교차 검증 |
| DB·캐시 | 실제 SQL 조회 수, HikariCP Active·Idle·Pending, cache hit rate(`hit/(hit+miss)`), miss·eviction·진행 중 로딩 수. 분모 0인 비율은 값 없음 | Hikari/Micrometer 바인딩 확인, 테스트 계측으로 SQL 실행 수 교차 검증, Caffeine 통계와 로더 계측 |
| 런타임·자원 | 프로세스·컨테이너 CPU, JVM Heap, GC 횟수·소요 시간, Tomcat 요청 처리 스레드, HTTP 풀 leased·idle·pending, Executor 실행·대기·거부 | Actuator/Micrometer 및 컨테이너 지표. HTTP 풀과 Executor는 선택한 구현의 지원 여부를 확인하고 필요하면 어댑터 계측 |
| 예산과 정리 | 영역별 대기·실행 시간, 단계별·전체 예산 초과, 응답 후 남은 작업 수 및 정리 소요 시간. HTTP·JDBC 실제 종료와 풀·허용권 반환 시점을 별도 관측 | 영역 타이머와 제한·취소 결과 카운터를 추가 검토하고 제어된 지연으로 교차 검증 |

메트릭은 `route`, `operation`, `result`처럼 유한한 태그만 사용한다. `stayId`, `roomId`, `requestId`는 필요 시 로그·추적의 상관관계 확인에만 사용한다. 자동 등록되는 메트릭과 자체 계측을 Phase 0에서 구분하고, 필요한 지표가 제공되지 않으면 대체 관측 방법이나 검증 제한을 보고서에 남긴다.

### 9.5 초기 성능 가설

9.1절에서 확정한 환경과 `R`에서 정상 상세 p95 ≤ 500ms, 정상 HTTP 성공률 ≥ 99.9%, 판매 가능 정상 픽스처의 유효 요금 제공률 ≥ 99%, Dropped Iterations 0을 검토한다. 제휴사 지연 실험에서는 상세 p95 ≤ 1,000ms, 인기 숙소 반복 실험에서는 hit rate ≥ 90%를 검토한다. 가격 비교 규칙은 모든 필수 테스트 통과가 완료 조건이다. 성능 수치는 운영 SLO나 실측 결과가 아니다. 이후 기준선을 바탕으로 변경하면 변경 이유와 전후 기준을 모두 남긴다.

## 10. 테스트 및 회귀 검증

| 유형 | 필수 검증 |
|---|---|
| Domain Unit Test | 동일 금액과 scale 차이, 상승·하락, 통화·포함 기준 불일치, 전체 숙박 총액, 객실·요금 ID·숙박 조건 불일치, 정상 품절과 요금제 삭제. 금액·통화의 허용 경계와 0·음수·지수 거부 |
| Application Unit Test | Fake `SupplierOfferPort`로 가격 재확인 유스케이스와 상태 변환, 매핑 누락 시 호출 생략, 품절과 조회 불가 분리, 잔여 시간 부족에 따른 선택 작업 생략. 단조 시계로 필수·선택 시한, 단계와 전체 Deadline 중 빠른 시한, 순차·병렬의 동일 전체 Deadline 검증 |
| Persistence Integration Test | Testcontainers의 운영 후보 버전 MySQL에 Flyway 적용. PK/FK/UNIQUE 적용 대상, NULL 및 CHECK, DB 생성 ID 양수·명시 시드 검증, 날짜·시간 왕복, 요약 없는 숙소, 실제 조회 SQL과 인덱스 확인. H2 결과를 MySQL 호환 증거로 사용하지 않는다. |
| HTTP Adapter Test | WireMock에서 정상·지연·Timeout·5xx·429·명시적 입력 오류·기타 4xx·비정상 JSON·필수 필드 누락·응답 식별자/날짜/인원 불일치. 정상 품절·요금제 삭제, 중복 ID/JSON 키, 가격·배열·본문 경계, 정상·비정상 객실 혼재의 전체 거부. OPEN 차단, HALF_OPEN 시험, 정상 복구와 재차 장애, 표본 분류·실제 호출 건수 검증. 사용자 입력과 통화만 다른 유효 응답은 서킷 성공으로 기록하고 공개 가격을 내리지 않는지 확인 |
| API Integration Test | 날짜·인원·판매 상태·404·가격·`partial`·리뷰 없음과 실패 구분. 제휴사와 리뷰 동시 실패, 필수 숙소 정보 실패, 장애 시 가격 재확인 `503`, 오류 내부 정보 비노출. 상세 캐시에 `ACTIVE`가 남아 있으나 DB는 `INACTIVE`인 경우를 포함해 캐시 우회와 미호출을 확인한다. 미존재·DB 조회 실패·필수 예산 초과에서도 제휴사 요청 0건을 확인하고, 활성 숙소의 HTTP 호출 전에 로컬 읽기 트랜잭션이 끝났는지 검증한다. |
| Module Test | 모듈별 공개 API 계약, `detail` 조합과 재확인 오케스트레이션, `offer` 공개 포트의 독립 조회·재확인. Repository·Entity가 공개 계약에 노출되지 않는지 확인 |
| Architecture Test | Spring Modulith의 순환·공개 경계·`allowedDependencies` 검증, ArchUnit의 `offer` Domain 외부 의존·Application→Adapter 참조·제휴사 DTO 노출 검증 |
| Concurrency Test | Bulkhead 상한과 거부 시 실제 미호출·점유 반환, HALF_OPEN에서 거부된 시도의 시험 허용권·표본 불변과 후속 정상 시험 호출, 무시 예외·동시 전이 경합 및 중복 반환 검증. 제한 Executor 대기·거부·취소·지연 완료, 호출 컨텍스트 격리, 만료된 큐 작업의 I/O 미시작, 응답 후 잔여 I/O·DB/HTTP 연결·Bulkhead 허용권 반환. 캐시 hit 시 DB 미호출, TTL 만료, 동시 miss, 동일 키 로딩 통합, 실패 후 재로딩. Admin 구현 시 커밋/롤백과 이전 버전 재삽입 경쟁 포함 |
| Performance Test | k6 기반 9절 시나리오, 동일 조건의 비교표, 장애 후 정상 복구 및 실행 환경 재현 |

단위·구조 테스트는 변경마다 일반 CI로 실행한다. 실제 MySQL과 WireMock을 포함한 통합·동시성 테스트는 컨테이너 사용이 가능한 별도 CI 작업에서 실행하고 병합 및 Phase 종료 조건에 포함한다. 각 테스트는 데이터·캐시·서킷 상태를 격리하고, 동시성은 고정 대기 시간에 의존하기보다 시작 게이트·테스트 시계와 최대 대기 제한으로 검사한다. 전체 부하 실행은 전용 환경에서 명시적으로 실행하고, 성능에 영향을 주는 변경 시 해당 시나리오를 기존 기준과 비교한다. 실행이 생략되거나 불안정하면 결과와 영향 범위를 기록한다. [Testcontainers MySQL 모듈](https://java.testcontainers.org/modules/databases/mysql/)

## 11. 개발 Phase와 진입 조건

모든 Phase에서 이전 단계의 해당 회귀 테스트를 통과해야 한다. 성능 결과는 실측 데이터와 함께 남기며, 목표가 미달해도 검증이 끝난 가설과 후속 판단을 구분한다. 계약 위반이나 미검증 회귀가 있으면 다음 Phase로 넘기지 않는다. 관측 지표는 각 기능 구현과 함께 추가한다.

| Phase | 목표 및 구현 범위 | 선행 조건 | 산출물 | 필수 검증과 회귀 | 완료 및 다음 Phase 진입 조건 |
|---|---|---|---|---|---|
| **0. Detailed Design & Harness** | API·모의 제휴사·데이터·도메인·모듈 규칙·실험 설계 및 실행 방식 확정. 향후 AI 하네스 구성 | 이 기획서 검토, MVP 범위 합의 | 상세 계약, ADR, 고정 버전·실험 프로파일, 하네스와 검증 절차 | 상태·데이터·테스트 추적표와 예시 검토, 버전 해석과 모듈 허용 규칙, HTTP·DB 제한/취소·잔여 작업, 복원력 조합의 확인 계획 수립 및 14절의 실행 검증 | 구현에 필요한 계약·값·실행 경로 확정. 14절의 필수 실행 증거, 검증 명령·픽스처·실험 프로파일이 기록되면 Phase 1 진입 |
| **1. Core Feature & Baseline** | 네 모듈, Flyway·시드, WireMock, 상세·가격 재확인 순차 API, 유한 안전 제한과 기본 관측 | 계약 확정, 실행 환경 및 버전 준비 | 실행 가능한 핵심 API, 마이그레이션, 구조 테스트, 성능 기준선 | Domain·Application·MySQL·HTTP·API·Module·Architecture 테스트와 정상 기준선. 캐시 우회용 조회 경로, 로컬 실패·판매 중지 시 제휴사 미호출, 트랜잭션 종료, 5.4절 계약을 검증 | `R`과 순차 안전 기준선·지표가 기록되고 핵심 계약 테스트 통과 시 Phase 2 진입 |
| **2. Resilience Engineering** | 목표 Timeout, Circuit Breaker, 영역별 Fallback, Bulkhead, 정상 복구 | 유한 제한의 기준선과 실패 주입 기능 | 복원력 정책, 상태 전이 테스트, 비교 결과 | 지연/5xx/429·잘못된 응답, 이중 장애, 차단·거부·HALF_OPEN 허용권, 정상 복구 및 재장애. Phase 1 핵심·구조 회귀 | 9.3절 비교군 1~4와 별도의 Deadline 비교 결과, 실제 호출·서킷 표본 증거를 확보하고 부분 응답·재확인 계약 유지 시 Phase 3 진입 |
| **3. Caching Engineering** | Caffeine, 동일 키 로딩 통합, 만료 실험 | 안정된 순차 조회와 장애 격리 | 캐시 정책·통계, stampede 재현, DB 읽기 및 p95/p99 비교 | hit/miss/TTL·중복 로딩·실패 복구, 오래된 상세 캐시와 재확인 캐시 우회. 이전 API·장애·구조·DB 회귀 | 인기 키·동시 만료에서 DB 호출을 정량적으로 설명하고 캐시 정책을 기록하면 Phase 4 진입 |
| **4. Concurrency Engineering** | 순차/병렬 비교, Executor 및 풀 제한, 선택적 Virtual Thread 검토 | 복원력과 캐시 설정 고정, 실행기와 풀 관측 가능 | 병렬 비교 결과와 기본 실행 방식 결정 | 비교군 4 ↔ 5, 부분 실패·동시 거부·컨텍스트·취소·잔여 호출과 커넥션·허용권 반환 확인. 이전 캐시·장애·API·구조 회귀 | 반복 비교와 잔여 자원 검증 완료, 채택 여부의 근거가 있으면 Phase 5 진입 |
| **5. Observability & Performance Engineering** | Prometheus/Grafana 대시보드 완성, 정상·부하·스파이크·장애·복구 실험, 병목 분석 | 비교군과 지표 정의 고정 | 대시보드, 실험별 원시 자료 및 비교 보고서 | 9절 실험과 이전 기능 전체 회귀. 부하 생성기 유효성 및 상태별 분모 확인 | 모든 필수 실험에 재현 단계·결과·가설 판정이 기록되면 Phase 6 진입 |
| **6. Portfolio Packaging** | 코드·의사결정·증거를 묶어 재현 가능하게 제공 | Phase 5 결과 검토 | README, 실행·장애 재현 가이드, ADR, API 문서, 성능 비교 보고서, 아키텍처 다이어그램, 검증 결과 및 AI 코드 리뷰 기록 | 새 환경에서 Compose 실행, 핵심 API와 장애 재현, 해당 커밋의 전체 필수 회귀 및 대표 성능 시나리오 재실행 | 다른 실행 환경에서도 핵심 결과의 의미와 절차를 재현하면 포트폴리오 완료. 성능 차이는 환경과 함께 설명 |

## 12. 상세 설계와 AI 하네스 연계

이 문서는 프로젝트 방향·범위·완료 기준의 상위 문서다. 아래는 향후 책임 배치다. 같은 변경에서 함께 갱신되는 내용은 하나의 문서로 합치고, 기획서와 상세 문서의 정책을 중복으로 관리하지 않는다.

| 예정 위치 | 책임 |
|---|---|
| `docs/ARCHITECTURE.md` | 모듈 경계·공개 타입·의존성 및 트랜잭션, 구조 테스트와 배포 모델 |
| `docs/DOMAIN_RULES.md`, `docs/API_SPEC.md` | 상태·가격 규칙의 판단표와 사례, 요청·응답 스키마·HTTP 코드·소비자 호환성 |
| `docs/SUPPLIER_API_SPEC.md` | 5.4절 모의 제휴사 계약의 상세 스키마, 정상·실패 픽스처, 검증·장애 주입 매트릭스 |
| `docs/DATA_MODEL.md` | 컬럼·제약·인덱스, Flyway, 시드와 데이터 불변식 |
| `docs/RESILIENCE_POLICY.md`, `docs/CACHE_POLICY.md` | 예산·타임아웃·서킷·Bulkhead·복구, 캐시 키·로딩·일관성 및 경합 검증 |
| `docs/PERFORMANCE_PLAN.md`, `docs/TEST_STRATEGY.md` | 시나리오·비교 기준·지표 분모와 측정 절차, 테스트 계층·실행 게이트·회귀 범위 |
| `docs/adr/` | 선택 근거·대안·운영 비용·변경 조건과 영향받는 계약 |
| `docs/experiments/` | 실험 ID, 커밋과 환경, 재현 명령, 원시 자료 위치, 결과와 해석 |
| `AGENTS.md`, `CLAUDE.md` | Codex와 Claude Code의 실행 규칙 및 상세 문서 진입점. 공통 업무 규칙을 한 곳에서 참조하고 도구별 실행 차이만 나눈다. |

하네스는 작업 전 변경 모듈·API·DDL·실험 설정의 영향을 파악하고, 관련 상세 문서와 테스트를 연결하도록 구성한다. 모듈 의존성·구현 방식은 구조 테스트, 비즈니스 규칙은 단위·계약 테스트, Phase 진입은 회귀 결과와 산출물로 검증한다. 기술 도입은 해결할 문제·비용·측정 방법을 남긴 뒤 진행한다. AI가 만든 변경도 사람이 가격 비교, Fallback, 타임아웃과 데이터 경계를 검토하고 PR에 실행 명령과 결과를 기록한다. 검증하지 않은 항목은 상태와 제한을 명시한다.

## 13. 기술 도입 및 확장 기준

| 기술 | 현재 판단과 향후 검토 조건 |
|---|---|
| Kafka | MVP 조회는 요청 안에서 결과가 필요하고 영속 이벤트 소비자가 없다. 내구성 있는 비동기 소비, 독립 재처리, 부하 분산이 필요할 때 처리량과 운영 비용을 비교한다. |
| Transactional Outbox | 데이터 수정과 외부 메시지 발행을 함께 보장할 흐름이 없다. 로컬 상태 변경과 이벤트 발행 사이 유실이 비즈니스 문제가 될 때 전달 보장·재처리 요구를 검토한다. |
| MSA | 단일 배포가 운영·재현 비용을 줄인다. 독립 배포·스케일링·장애 격리가 한 모듈에서 실제로 요구되고 모듈 분리 비용을 정당화할 지표가 있으면 검토한다. |
| Kubernetes | Compose로 단일 앱과 의존성을 재현한다. 여러 배포 단위 관리, 가용성·롤링 배포·스케줄링이 운영 요구가 될 때 검토한다. |
| 분산 락 | JVM 내부 원자적 로딩이면 동일 키 캐시 중복을 줄일 수 있다. 다중 인스턴스의 동일 자원 변경에 DB 제약·트랜잭션만으로 불변식을 유지하기 어려울 때 검토한다. |
| Event Sourcing | 숙소 상세는 현재 상태 조회 중심이다. 상태 변경 이력 재구성과 과거 시점 분석이 핵심 사업 요구가 될 때 저장·재생 비용을 검토한다. |
| CQRS | 단순 조회와 후속 Admin 수정은 현재 모델로 충분하다. 쓰기 규칙과 읽기 트래픽의 요구가 분리되고 별도 읽기 모델의 동기화 비용을 감수할 때 검토한다. |
| WebFlux | 동기 MVC·RestClient 기반 흐름에서 타임아웃·자원 상한과 병렬화 효과를 먼저 검증한다. 블로킹 I/O 대기가 병목이고 저장소·클라이언트까지 비동기 전환이 필요한 근거가 생기면 검토한다. |
| Redis | 단일 JVM은 Caffeine을 사용한다. 다중 인스턴스에서 공유 캐시·무효화 동기화가 필요하면 Redis를 선택 비교 실험에 추가하고 네트워크 비용과 최신성을 측정한다. |
| Virtual Thread | 구현 필수 범위는 제한 Executor 병렬 비교까지다. 스레드 대기 비용이 관측되면 동일한 DB·HTTP·Bulkhead 상한으로 비교한다. |

## 14. Phase 0 확정 항목과 검증 상태

### 14.1 버전 후보와 공식 근거

- `CONFIRMED`는 인용한 공식 문서나 버전 태그에서 확인한 사실이다.
- `PROPOSED`는 구현 전 검증할 채택 후보 또는 정책 초기값이다.
- `REQUIRES_RUNTIME_VALIDATION`은 실제 의존성 해석이나 실행 증거가 필요한 항목이다.
- `UNVERIFIED`는 공식 자료에서 충분한 근거를 확보하지 못한 항목이다.

다음 버전은 Phase 0의 검증 출발점이다. Boot 3.5 계열은 기존에 확정된 버전이 없고 3.5.16을 끝으로 OSS 지원이 종료됐다. Java 21을 지원하는 Boot 4.1 계열과, 정확히 해당 Boot 패치를 참조하는 Modulith 2.1 계열을 먼저 검증한다. 릴리스 번호가 더 큰지만으로 후보를 바꾸지 않는다. 채택 직전에 지원 기간, 공식 보안 공지와 해석된 전이 의존성을 다시 확인한다. [Spring Boot 3.5 OSS 지원 종료](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) · [Spring 지원 정책](https://spring.io/support-policy/) · [Spring Boot 보안 공지](https://github.com/spring-projects/spring-boot/security/advisories)

| 검토 대상 | 상태 | 확인 내용과 Phase 0 선택 기준 |
|---|---|---|
| Java 21 · Spring Boot · Spring Framework · Spring MVC | `CONFIRMED` | Boot 4.1.3 요구사항은 Java 21을 지원하고 Framework 7.0.11 이상을 요구한다. MVC와 `RestClient`는 Framework 계열에 맞추고 Spring Boot BOM으로 정렬한다. [Boot 4.1 요구사항](https://docs.spring.io/spring-boot/4.1/system-requirements.html) · [Boot 4.1.3 릴리스](https://spring.io/blog/2026/11/20/spring-boot-4-1-3-available-now/) |
| Gradle | `PROPOSED` | 8.14.5 Wrapper를 후보로 한다. Boot 4.1 문서의 Gradle 8.14+와 Gradle의 Java 21 실행 요건이 겹치는 범위다. Wrapper 배포 체크섬과 JDK 21 toolchain·배포판/패치를 고정한다. [Gradle 호환성 표](https://docs.gradle.org/current/userguide/compatibility.html) · [Gradle 8.14.5 릴리스](https://docs.gradle.org/8.14.5/release-notes.html) |
| Spring Modulith · ArchUnit | `PROPOSED` | Modulith 2.1.3 태그의 POM이 Boot 4.1.3을 참조한다. 2.1 참조 문서의 호환성 표에는 2.1 행이 없으므로 태그를 근거로 조합을 제안한다. Modulith BOM을 적용하고, ArchUnit은 해석된 버전과 명시적 테스트 의존성이 일치하는지 확인한다. Java 21 산출물의 구조 테스트가 필요하다. [Modulith 2.1.3 POM](https://github.com/spring-projects/spring-modulith/blob/2.1.3/pom.xml) · [호환성 표](https://docs.spring.io/spring-modulith/reference/2.1/appendix.html) · [ArchUnit 가이드](https://www.archunit.org/userguide/html/000_Index.html) |
| Spring Data JPA · Hibernate · Connector/J · HikariCP · Flyway · Caffeine | `CONFIRMED` | Boot 4.1.3 BOM 문서의 관리값은 각각 4.1.3, 7.4.15.Final, 26.10.0, 7.0.2, 12.4.0, 3.2.4다. 애플리케이션은 BOM 값을 우선 사용하며 실제 해석값은 별도로 검증한다. [Boot 4.1 관리 좌표](https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html) |
| MySQL · Connector/J · Flyway MySQL | `PROPOSED` | MySQL 8.4 LTS의 지원 패치를 선택하고, Flyway Core와 같은 버전의 `flyway-mysql` 및 Connector/J를 함께 검증한다. Flyway 공식 MySQL 페이지의 확인 버전 목록에는 8.4가 명시돼 있지 않아 실제 이미지에서 마이그레이션·검증을 실행해야 한다. [MySQL LTS](https://dev.mysql.com/doc/refman/8.4/en/mysql-releases.html) · [Connector/J 호환성](https://dev.mysql.com/doc/connector-j/en/connector-j-versions.html) · [Flyway MySQL 지원](https://documentation.red-gate.com/flyway/reference/database-driver-reference/mysql) |
| `RestClient` · HTTP Client · Request Factory | `PROPOSED` | `HttpComponentsClientHttpRequestFactory`와 Boot BOM의 Apache HttpClient 5.6.5 Classic을 명시적으로 구성한다. 공유 연결 관리자에 총/경로별 상한을 두고, 풀 임대와 응답은 `RequestConfig`, 연결은 `ConnectionConfig` 및 해당 소켓/TLS 설정을 근거로 구성한다. 요청별 컨텍스트 구성 API의 존재는 확인했으며, 적용 우선순위·요청별 잔여 예산과 취소 전달은 실행 검증 대상이다. [Spring 팩토리 Javadoc](https://docs.spring.io/spring-framework/docs/7.0.x/javadoc-api/org/springframework/http/client/HttpComponentsClientHttpRequestFactory.html) · [Apache Classic 설정](https://hc.apache.org/httpcomponents-client-5.6.x/migration-guide/migration-to-classic.html) · [Boot BOM](https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html) |
| Resilience4j | `PROPOSED` | `v2.4.0` Core의 `resilience4j-circuitbreaker`·`resilience4j-bulkhead`를 후보로 한다. Spring Boot 스타터 AOP 대신 6.3절의 명시적 조합을 검증한다. 공식 이슈에 Boot 4 스타터의 2.4.0 BOM 누락이 보고돼 있다. Micrometer 바인딩은 선택 조합에서 따로 확인한다. [Resilience4j 2.4.0 릴리스](https://github.com/resilience4j/resilience4j/releases/tag/v2.4.0) · [Boot 4 스타터 BOM 이슈](https://github.com/resilience4j/resilience4j/issues/2427) |
| WireMock · Testcontainers | `PROPOSED` | WireMock 3.13.2 standalone 또는 공식 이미지로 모의 API를 재현한다. Testcontainers는 Boot BOM의 2.0.5 MySQL 모듈을 출발점으로 하고 Compose와 같은 MySQL 버전 및 대상 Docker·CI의 CPU 아키텍처에서 확인한다. [WireMock 배포](https://wiremock.org/docs/download-and-installation/) · [Testcontainers MySQL](https://java.testcontainers.org/modules/databases/mysql/) · [Docker 런타임 요구사항](https://java.testcontainers.org/supported_docker_environment/) |
| Actuator · Micrometer | `CONFIRMED` | Actuator는 Boot 4.1.3 계열, Prometheus Registry는 BOM의 Micrometer 1.17.3을 따른다. 공식 문서에서 Prometheus 스크레이프 엔드포인트를 제공한다. 실제 노출·수집·바인더 목록은 실행 검증 대상이다. [Boot 4.1 Metrics](https://docs.spring.io/spring-boot/4.1/reference/actuator/metrics.html) · [Boot BOM](https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html) |
| Prometheus · Grafana · k6 · Docker Compose | `PROPOSED` | 지원 중인 Prometheus 안정/LTS 계열, Grafana와 k6 안정 버전, 호스트·CI가 지원하는 Compose 플러그인을 후보로 한다. 실제 버전·이미지 태그/다이제스트를 고정하고 스크레이프·대시보드 조회·고정 유입률 시나리오·Compose 설정 해석을 검증한다. [Prometheus 지원 주기](https://prometheus.io/docs/introduction/release-cycle/) · [Grafana 이미지](https://grafana.com/docs/grafana/latest/setup-grafana/installation/docker/) · [k6 릴리스](https://grafana.com/docs/k6/latest/release-notes/) · [Compose 릴리스](https://docs.docker.com/compose/releases/release-notes/) |

### 14.2 Phase 1 진입 전 실행 검증

Phase 0에서는 대표 픽스처와 최소 실행 경로로 기술 가정을 확인한다. 실제 상세·재확인 API의 전체 계약과 부하·복구 검증은 11절의 기능 Phase 종료 기준을 따른다.

| 검증 항목 | 상태 | 필요한 증거 |
|---|---|---|
| 실제 의존성·보안·재현성 | `REQUIRES_RUNTIME_VALIDATION` | 고정한 Java·Wrapper·Boot/Modulith BOM으로 컴파일·최소 컨텍스트 실행 및 테스트 런타임 구성 확인. `dependencies`와 `dependencyInsight`에서 선택 버전과 충돌 원인을 기록하고 의존성 잠금·검증 체크섬과 이미지 버전을 확정한다. 공식 지원 기간·보안 공지와 비교하고 예외 버전 선택은 근거를 남긴다. |
| 모듈 경계와 ArchUnit | `REQUIRES_RUNTIME_VALIDATION` | 3.3절의 빈 배열·생략·공개 API·금지 의존성·순환 통제 증거. JVM 21로 만든 클래스에 구조 검사 실행 |
| MySQL·JPA·Flyway 및 DB 제한 | `REQUIRES_RUNTIME_VALIDATION` | 4.1절의 키·제약과 날짜 왕복, 캐시 없이 DB를 읽는 투영 쿼리와 읽기 트랜잭션 종료를 확인한다. 선택 버전에서 풀 포화·실행 지연·취소·소켓 장애를 주입해 연결 반환 및 서버 쿼리 종료 범위를 확인한다. |
| HTTP 풀·요청별 제한·정리 | `REQUIRES_RUNTIME_VALIDATION` | 풀 포화, 새 연결 및 재사용, DNS/TLS, 헤더·느린 본문을 분리해 설정 효과를 확인한다. 동적 요청 설정의 적용 우선순위, 취소·본문 상한에서 읽기 종료와 커넥션 반환/폐기를 확인한다. 지원이 부족하면 유한한 고정 제한과 별도 결과 대기 정책을 검증한다. |
| RequestDeadline과 순차 실행 경계 | `REQUIRES_RUNTIME_VALIDATION` | 단조 시계와 게이트로 작업 누락·늦은 결과·잔여 작업 종료를 검증한다. 응답 대기와 실제 자원 사용을 통제하는 실행 방식 및 9.3절의 공통 설정을 확정한다. |
| Circuit Breaker·Bulkhead 조합 | `REQUIRES_RUNTIME_VALIDATION` | 6.2~6.3절 순서·무시 예외·표본과 HALF_OPEN 상태 전이, OPEN 물리 호출 0건, 동시 거부와 풀·허용권 복귀를 후보 버전에서 확인한다. 불변식과 충돌하면 순서/버전/경계 조정 근거를 남긴다. 전체 장애 부하 비교는 Phase 2에서 완료한다. |
| 계약·픽스처·캐시 | `REQUIRES_RUNTIME_VALIDATION` | 5절의 상태·날짜·금액·본문 경계와 정상 품절·요금제 삭제·선택 오류를 픽스처 및 상세 계약 검증 항목에 연결한다. Caffeine의 동일 캐시·동일 키 성공 로딩 원자성, 실패 후 재로딩·캐시 우회 경로를 구분해 검증 계획을 확정한다. [Caffeine 로딩 문서](https://github.com/ben-manes/caffeine/wiki/Population) |
| 계측과 비교 설정 | `REQUIRES_RUNTIME_VALIDATION` | 최소 Actuator–Prometheus 수집과 대체 계측 방법, 로컬·CI 컨테이너 실행, k6 요청 제한과 부하 생성 조건을 확인한다. 자동 계측과 직접 계측은 실제 SQL·HTTP 호출 수 및 큐·풀 상태와 교차 검증한다. |
| 문서만으로 확인이 부족한 범위 | `UNVERIFIED` | 정확한 Flyway·MySQL 이미지 조합, HTTP/JDBC 요청별 동적 timeout과 취소 전파, 후보군의 최종 보안·지원 상태는 위 실행·릴리스 확인 전까지 미확정이다. 포트폴리오 대상 채용 링크의 공고 본문은 확인하지 못했으며 기업 내부 아키텍처나 요구사항을 설계 근거로 사용하지 않는다. |

### 14.3 후속 Phase와 확장 검토

| 항목 | 확정 시점과 증거 |
|---|---|
| 시간 배분·서킷·Bulkhead·Executor·캐시 튜닝 | `PROPOSED`. 구현에 필요한 초기값과 검증 방법은 Phase 0에서 정한다. 용량·복구·만료·잔여 작업 실측으로 각 기능 Phase에서 튜닝한다. |
| 기준 부하 `R`와 성능 가설 | `PROPOSED`. Phase 1의 예비 실험으로 `R`을 정하고 9절의 반복 측정으로 판단한다. 가설을 바꾸면 전후 기준과 근거를 함께 기록한다. |
| 후속(P1·P2 검토 범위) | 운영자 수정과 커밋 후 무효화, 혜택 관리, 영속 제휴사 매핑·복수 제휴사, Virtual Thread·Redis 비교는 기존 확장 조건을 따른다. 요구와 병목 근거가 생기면 사용 범위와 우선순위를 결정한다. |

이번 기획서 검토에서 확인한 증거는 문서와 공식 소스에 한정된다. Gradle 의존성 해석, 라이브러리 바인딩, 애플리케이션 테스트 및 부하 실험의 증거는 후속 Phase에서 기록한다.

### 14.4 Phase별 실행 증거 보완

- Phase 0은 본 하네스의 자동·실세션 검증과 14.2절의 제품 실험을 각각 확인한다. 제품 실험 증거에는 해석된 의존성과 이미지 식별자, 실제 명령, 종료 상태 및 테스트/계측 결과, 확인 범위와 남은 한계를 남긴다. 계획·모의 실행만으로 Phase 1 진입 기준을 충족하지 않는다. [조사 R01–R07](docs/research/harness-findings.md)
- Phase 1의 DB 계약 픽스처는 정상 쓰기에서 NULL과 판매 상태의 소문자·후행 공백을 검증하고 UTC 왕복을 확인한다. API 계약에는 로컬 판매 중지·조회 실패에서 제휴사 물리 호출 0건을 포함한다. 환경과 실행 증거를 기준선에 연결한다.
- Phase 2·4의 시한 실험은 응답 시각, 물리 I/O 종료, 풀·허용권 반환 시각과 실제 공급사 호출 수를 독립적으로 기록한다. 고정 시계·게이트나 지연 픽스처로 OPEN/HALF_OPEN 경계, 풀 포화와 느린 본문, 결과 채택과 정리 사이의 경합을 재현한다.
- Phase 3은 동일 키 성공 로더 실행 수, 실패 후 재로딩, 다른 키 독립 실행과 캐시를 우회한 실제 SQL 호출을 각각 확인한다. Phase 5는 유효한 유입률과 상태별 분모·원시 자료를 확인한다. Phase 6은 새 환경에서 근거가 연결된 재현 명령으로 기존 완료 조건을 확인한다.

- 하네스 운영 방식과 등급별 실행 게이트는 [하네스 운영 문서](docs/HARNESS.md)를 따른다. Phase Registry는 이 절과 11절을 참조한다. 도구 체인과 제품 테스트가 아직 없을 때 해당 게이트는 미구성으로 남긴다. 로컬 작업 완료와 Phase 승격은 별개의 판단이며, 도구를 설치했다는 사실만으로 14.2절의 실행 증거를 대신할 수 없다.
