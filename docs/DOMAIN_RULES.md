# Domain Rules

상태·가격 판단표와 사례를 관리한다. 정책 근거는 PROJECT_PLAN 5절, 4.3절이다. 각 규칙은 아래 추적표의 테스트로 검증한다.

## 숙박 조건

| 규칙 | 기준 | 위반 처리 |
|---|---|---|
| 날짜 | ISO `YYYY-MM-DD`, 연도 0001~9999, 숙소 현지 달력의 `[checkIn, checkOut)` | `400 INVALID_REQUEST` |
| 기간 | 1~30박 | `400 INVALID_REQUEST` |
| 인원 | 정수 1~8 | `400 INVALID_REQUEST` |
| 과거 체크인 | 판매 가능 숙소의 `time_zone` 기준 오늘 이전 | `400 INVALID_REQUEST`, `CHECK_IN_IN_PAST`(숙소 확인 후 판단) |
| 외부 ID | `[A-Za-z0-9_-]{1,128}`, 대소문자 구분 불투명 문자열 | `400 INVALID_REQUEST` 또는 제휴사 계약 위반 |

## 금액

- 금액은 문자열에서 만든 `BigDecimal`이며 전체 숙박 기간의 세금·필수 수수료 포함 총액(`basis = TOTAL_INCL_TAX_FEES`)이다.
- 형식 `(0|[1-9][0-9]{0,11})(\.[0-9]{1,6})?` 전체 일치, 최대 19자, 0 초과. 통화별 유효 소수 자릿수는 KRW 0, USD 2이며 후행 0은 허용한다.
- 비교는 같은 통화에서만 `compareTo`로 한다. 반올림·환전하지 않는다.

| 사례 | 결과 |
|---|---|
| `240000` KRW, `240000.00` KRW | 유효, 서로 같음 |
| `240000.01` KRW, `1.001` USD | 자릿수 초과로 거부 |
| `0`, `0.00`, `-1`, `+1`, `01`, `1e5`, `" 1"` | 거부 |
| `999999999999` KRW, `999999999999.99` USD | 최대값으로 유효 |
| `1000000000000` KRW | 정수부 13자리로 거부 |
| `EUR`, `krw`, `basis=PER_NIGHT` | 미지원 통화·포함 기준으로 거부 |
| 같은 조건 `240000` vs `255000` | `PRICE_CHANGED`, `direction=INCREASED` |
| 통화가 다른 유효 응답 | 비교 중단, `503 PRICE_CHECK_UNAVAILABLE` |

## 상세 조회 상태

| 영역 | 상태 | 판단 |
|---|---|---|
| offers | `AVAILABLE` | 계약을 통과한 응답에 판매 가능 요금이 1개 이상 |
| offers | `SOLD_OUT` | 유효한 `NO_INVENTORY`(빈 배열 또는 전부 품절) |
| offers | `UNKNOWN` | 통신 실패·계약 위반·매핑 누락·차단·예산 소진. 가격을 반환하지 않음 |
| reviews | `AVAILABLE` / `EMPTY` / `UNAVAILABLE` | 1건 이상 / 행 없음 또는 0건 / 조회 실패·예산 초과 |
| `partial` | `true` | `offers.UNKNOWN` 또는 `reviews.UNAVAILABLE`이 있을 때만 |

## 가격 재확인 판단표

| 순서 | 조건 | 결과 | 제휴사 호출 |
|---|---|---|---|
| 1 | 형식·범위 위반 | `400 INVALID_REQUEST` | 없음 |
| 2 | 숙소 없음 또는 `INACTIVE`(캐시 우회 DB 조회) | `404 STAY_NOT_FOUND` | 없음 |
| 3 | 로컬 조회 실패·필수 예산 소진 | `503 STAY_DATA_UNAVAILABLE` | 없음 |
| 4 | 현지 날짜 기준 과거 체크인 | `400 INVALID_REQUEST` | 없음 |
| 5 | 매핑 누락·제휴사 단계 예산 부족·Bulkhead 거부·서킷 OPEN | `503 PRICE_CHECK_UNAVAILABLE` | 없음 |
| 6 | 계약상 명시된 선택 거부(`400 INVALID_SELECTION`) | `400 INVALID_SELECTION` | 1회, 서킷 표본 제외 |
| 7 | 계약 위반·Timeout·5xx·429·기타 4xx | `503 PRICE_CHECK_UNAVAILABLE` | 1회, 실패 표본 |
| 8 | 유효 `NO_INVENTORY` / `RATE_REMOVED` | `200 SOLD_OUT` + reason | 1회, 성공 표본 |
| 9 | 유효 `AVAILABLE`, 같은 통화·같은 금액 | `200 CONFIRMED` | 1회 |
| 10 | 유효 `AVAILABLE`, 같은 통화·다른 금액 | `200 PRICE_CHANGED` + direction | 1회 |
| 11 | 유효 `AVAILABLE`, 사용자 통화와 다름 | `503 PRICE_CHECK_UNAVAILABLE`, 제휴사 응답은 성공 표본 | 1회 |

## 추적표

| 규칙 | Phase 0 검증 | Phase 1 필수 테스트 |
|---|---|---|
| 금액 형식·자릿수·통화·기준 | `SupplierContractFixtureTest.amountsWithinContract/OutsideContract/basisAndComparisonRules` | Domain Unit Test → `MoneyTest`, `PriceComparisonTest` |
| 응답 계약 전체 거부 | `SupplierContractFixtureTest.invalid*` | HTTP Adapter Test → `HttpSupplierOfferAdapterTest` |
| 가격 재확인 판단표 2~11 | — | `OfferServiceTest`, `StayDetailServiceTest`, `StayApiIntegrationTest` |
| 판매 상태 정확 일치 | `MysqlJpaFlywayTest.generatedIdsArePositiveAndSaleStatusIsExact` | Persistence Integration Test → `StaySchemaContractTest` |
| 캐시 우회 판매 상태 | `MysqlJpaFlywayTest.saleStateProjectionReadsDbAndEndsTransaction` | API Integration Test(캐시 `ACTIVE`, DB `INACTIVE`) → `StayApiIntegrationTest.recheckBypassesTheDetailCache…`, `StayCatalogIntegrationTest` |
| 단계·전체 시한 | `RequestDeadlineTest` | Application Unit Test → `RequestDeadlineTest`, `StayDetailServiceTest` |
