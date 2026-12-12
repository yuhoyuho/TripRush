# API Specification

공개 HTTP 계약이다. 정책 근거는 PROJECT_PLAN 5.1~5.3절이며 판단 순서는 `DOMAIN_RULES.md`를 따른다. 모든 본문은 UTF-8 `application/json`이다.

## GET /stays/{stayId}/detail

| 입력 | 위치 | 타입 | 검증 |
|---|---|---|---|
| `stayId` | 경로 | 양의 signed 64비트 정수 | 형식·범위 오류 `400` |
| `checkIn`, `checkOut` | 쿼리 | `YYYY-MM-DD` | 유효 날짜, `checkOut > checkIn`, 1~30박 |
| `guests` | 쿼리 | 정수 | 1~8 |

응답 `200` 스키마:

| 필드 | 타입 | 규칙 |
|---|---|---|
| `stay.id`, `stay.name`, `stay.description`, `stay.timeZone` | number, string, string, IANA string | 필수 |
| `offers.status` | `AVAILABLE` \| `SOLD_OUT` \| `UNKNOWN` | 필수 |
| `offers.items[]` | `{roomId, rateId, price{amount, currency, basis}}` | 판매 가능으로 확인된 항목만. `SOLD_OUT`·`UNKNOWN`이면 빈 배열 |
| `reviews.status` | `AVAILABLE` \| `EMPTY` \| `UNAVAILABLE` | 필수 |
| `reviews.count`, `reviews.averageRating` | number \| null | `EMPTY`는 `0`/`null`, `UNAVAILABLE`은 `null`/`null` |
| `partial` | boolean | `offers.UNKNOWN` 또는 `reviews.UNAVAILABLE`일 때 `true` |

`price.amount`는 문자열이다. 숫자 타입으로 바꾸지 않는다.

## POST /stays/{stayId}/price-check

요청 본문(모두 필수): `roomId`, `rateId`(ID 규칙), `checkIn`, `checkOut`, `guests`, `displayedPrice{amount, currency, basis}`. `displayedPrice`는 금액 규칙을 따르며 위반은 `400 INVALID_REQUEST`다.

| 상태 | 본문 |
|---|---|
| `200` | `{"status":"CONFIRMED","checkedAt","currentPrice"}` |
| `200` | `{"status":"PRICE_CHANGED","direction":"INCREASED"\|"DECREASED","checkedAt","currentPrice"}` |
| `200` | `{"status":"SOLD_OUT","reason":"NO_INVENTORY"\|"RATE_REMOVED","checkedAt"}` (가격 없음) |
| `503` | `{"status":"UNAVAILABLE","code":"PRICE_CHECK_UNAVAILABLE"}` |

`checkedAt`은 제휴사 응답 검증을 마친 UTC `Instant`(ISO-8601, `Z`)이며 가격 유효기간이 아니다. 재확인 결과는 캐싱하지 않는다.

## 오류 본문

| HTTP | `code` | 적용 |
|---|---|---|
| `400` | `INVALID_REQUEST` | 형식·범위·과거 체크인. `violations[{field, code}]` 포함 |
| `400` | `INVALID_SELECTION` | 제휴사 계약상 명시된 선택 거부(재확인만) |
| `404` | `STAY_NOT_FOUND` | 숙소 없음 또는 `INACTIVE`(두 API 공통, 구분하지 않음) |
| `503` | `STAY_DATA_UNAVAILABLE` | 필수 숙소 조회 실패·예산 소진(두 API 공통) |
| `503` | `PRICE_CHECK_UNAVAILABLE` | 재확인 제휴사 단계 실패 |

본문이 JSON 객체가 아니거나 파싱할 수 없으면 `violations[{field:"body", code:"INVALID_FORMAT"}]`이다. 통화가 미지원이면 통화별 소수 자릿수를 판단하지 않는다(형식 위반만 `INVALID_AMOUNT`). 예상하지 못한 내부 오류는 `500 {"code":"INTERNAL_ERROR"}`이며 상세를 넣지 않는다.

`violations[].code`의 초기 값: `REQUIRED`, `INVALID_FORMAT`, `OUT_OF_RANGE`, `MUST_BE_AFTER_CHECK_IN`, `STAY_TOO_LONG`, `CHECK_IN_IN_PAST`, `UNSUPPORTED_CURRENCY`, `UNSUPPORTED_BASIS`, `INVALID_AMOUNT`. 원본 제휴사 메시지·예외·스택 트레이스·설정은 응답에 넣지 않는다.

## 소비자 호환성

- 응답 필드 추가는 호환 변경이다. 소비자는 모르는 필드를 무시한다.
- 기존 필드 삭제·의미 변경·상태 값 삭제, `code` 값 변경은 비호환 변경이며 ADR과 버전 경로 변경을 요구한다.
- 새 상태 값 추가는 비호환으로 취급한다. 소비자가 열거형을 닫힌 집합으로 처리할 수 있기 때문이다.
- 예시 본문은 PROJECT_PLAN 5.3절을 기준으로 하며 Phase 1 API Integration Test의 기대값으로 사용한다.
