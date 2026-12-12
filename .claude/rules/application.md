---
paths:
  - "src/**"
  - "**/build.gradle*"
  - "**/settings.gradle*"
  - "**/compose*.y*ml"
---
# TripRush 구현 검증

- 모듈, HTTP, MySQL, 캐시 또는 경합 변경은 기획서 §3–8 및 §10–11의 해당 계약을 실행 증거에 연결한다. Spring Modulith와 ArchUnit의 범위를 구분한다.
- API 계약 오류·품절을 분리한다. 데이터 경계, 마이그레이션은 운영 후보 MySQL과 Flyway 조합에서 검증한다.
- 시한 또는 취소 변경은 요청 결과와 물리 호출·자원 반환을 각각 검증한다. 가격 재확인 캐시 우회·판매 불가에서 미호출을 회귀에 포함한다.
