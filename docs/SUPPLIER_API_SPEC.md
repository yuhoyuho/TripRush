# Supplier API Specification (WireMock 시뮬레이션)

PROJECT_PLAN 5.4절 모의 제휴사 계약의 상세 스키마, 픽스처와 장애 주입 매트릭스다. Phase 0 픽스처는 `spikes/phase0/src/test/resources/supplier/`, WireMock 매핑 예시는 `spikes/phase0/wiremock/mappings/`에 있다.

## 엔드포인트

| 작업 | 요청 |
|---|---|
| 객실·요금 조회 | `GET /supplier/v1/stays/{supplierStayId}/offers?checkIn&checkOut&guests` |
| 선택 재확인 | `POST /supplier/v1/stays/{supplierStayId}/price-check`, 본문 `{roomId, rateId, checkIn, checkOut, guests}` |

`displayedPrice`는 보내지 않는다. `stayId → supplierStayId`는 `offer`가 소유한 고정 매핑으로 해석하며 미등록이면 호출하지 않는다.

## 응답 스키마

| 응답 | 필수 필드 | 규칙 |
|---|---|---|
| 공통 `200` | `supplierStayId`, `checkIn`, `checkOut`, `guests`(정수), `status` | 요청과 정확히 일치 |
| 조회 `AVAILABLE` | `rooms[]{roomId, rates[]{rateId, available, price?}}` | 판매 가능 요금 1개 이상 |
| 조회 `NO_INVENTORY` | `rooms[]` | 빈 배열 또는 전부 `available=false` |
| 재확인 `AVAILABLE` | `roomId`, `rateId`, `available=true`, `price` | 선택 ID 일치 |
| 재확인 `NO_INVENTORY`, `RATE_REMOVED` | `roomId`, `rateId`, `available=false` | `price` 없음 |
| 재확인 `400 INVALID_SELECTION` | `code`, 요청 ID·날짜·인원 | 계약 충족 시에만 선택 오류 |
| 오류 | `400 INVALID_REQUEST`, `404 SUPPLIER_STAY_NOT_FOUND`, `429 RATE_LIMITED`, `503 SUPPLIER_ERROR` | 제휴사 실패로 분류 |

상한: 객실 32, 객실당 요금 1~16, 전체 요금 512, `roomId` 응답 내 유일, `rateId` 객실 내 유일, 본문 압축 해제 후 256 KiB. 중복 JSON 키·누락·`null`·타입 오류·조건 불일치·상한 초과는 응답 전체 위반이다. 정의되지 않은 필드는 무시한다.

## 픽스처 카탈로그

| 파일 | 기대 결과 |
|---|---|
| `valid/offers-available.json` (5.4절 예시) | `AVAILABLE`, `rate-2` 품절은 제외 |
| `valid/offers-no-inventory.json` | `SOLD_OUT` |
| `valid/recheck-available.json` (`240000.00`) | `AVAILABLE`, 표시가 `240000`과 동일 금액 |
| `valid/recheck-no-inventory.json`, `valid/recheck-rate-removed.json` | `SOLD_OUT` + reason |
| `invalid/offers-duplicate-key.json` | 중복 키(`guests`) 위반 |
| `invalid/offers-guests-mismatch.json` | 조건 불일치 |
| `invalid/offers-amount-number.json` | 금액 JSON 숫자 타입 |
| `invalid/offers-duplicate-room.json` | 중복 `roomId` |
| `invalid/offers-mixed-bad-price.json` | 정상 객실과 잘못된 가격 혼재, 전체 폐기 |
| `invalid/offers-available-without-sellable.json` | `AVAILABLE`인데 판매 가능 요금 없음 |
| `invalid/recheck-removed-with-price.json` | 품절에 가격 포함 |
| `invalid/recheck-rate-mismatch.json` | 선택 ID 불일치 |
| `invalid/recheck-unsupported-currency.json` | 미지원 통화 `EUR` |
| `invalid/recheck-missing-price.json` | 판매 가능인데 가격 누락 |
| `invalid/recheck-malformed.json` | 비정상 JSON |

Phase 0에서 정상 5종·위반 11종을 WireMock으로 제공해 계약 검증기로 판정했다(`SupplierContractFixtureTest`, 37건 통과).

## 장애 주입 매트릭스

| 주입 | WireMock 설정 | 기대 분류 | Phase 0 확인 |
|---|---|---|---|
| 헤더 지연 | `fixedDelayMilliseconds` | 응답 제한 초과, 실패 표본 | 425ms 제한 → 431~455ms |
| 느린 본문 | `chunkedDribbleDelay` | 청크 간격 > 425ms면 실패. 총 시간은 채택 시한으로 판정 | 600ms 간격 실패, 200ms 간격 2초 성공 |
| 본문 상한 | 600 KiB chunked | 계약 위반, `cancel()` 후 연결 폐기 | 266,240B에서 중단 |
| 5xx·429 | `status` | 실패 표본, 재시도 없음 | 재시도 끈 클라이언트 1회 도달 |
| 리다이렉트 | `302` + `Location` | 계약 외 3xx, 추적하지 않음 | 302 수신, 대상 0회 |
| 선택 거부 | `400 INVALID_SELECTION` 계약 본문 | 입력 거부, 표본 제외 | Phase 2 HTTP Adapter Test |
| 연결 실패 | 비라우팅 주소·컨테이너 중지 | 실패 표본 | 50ms 제한 → 52~56ms |

## 클라이언트 구성 요구

자동 재시도·리다이렉트·압축 요청을 끈다. 요청별 제한은 기본 `RequestConfig`를 복사해 만든다. 근거와 실측은 ADR-0002를 따른다.
