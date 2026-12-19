# Architecture Decision Records

선택 근거·대안·운영 비용·변경 조건과 영향받는 계약을 기록한다(PROJECT_PLAN 12절). 상태는 Proposed → Accepted → Superseded/Deprecated 순서로 바뀌며, 대체 시 새 ADR 번호를 링크한다.

| ADR | 제목 | 상태 | 날짜 | 관련 검증 |
|---|---|---|---|---|
| [0001](0001-stack-and-version-pinning.md) | 후보 스택과 버전 고정, 재현성 통제 | Accepted | 2026-12-12 | dependencies, module-boundary |
| [0002](0002-supplier-http-client-configuration.md) | 제휴사 HTTP 클라이언트 구성과 제한 | Accepted | 2026-12-12 | http-client |
| [0003](0003-database-limits-and-error-mapping.md) | DB 시간 제한·UTC 왕복과 제약 오류 매핑 | Accepted | 2026-12-12 | mysql-jpa-flyway |
| [0004](0004-resilience-composition-order.md) | Bulkhead → Circuit Breaker 조합과 표본 분류 | Accepted | 2026-12-12 | resilience-combination, request-deadline |
| [0005](0005-metrics-binding-and-load-generation.md) | 자동·직접 계측 경계와 부하 생성 조건 | Accepted | 2026-12-12 | instrumentation, contract-fixture-cache |
| [0006](0006-parallel-optional-areas.md) | 상세 선택 영역의 병렬 실행과 기본 순차 유지 | Accepted | 2026-12-15 | phase4-concurrency |
| [0007](0007-fresh-environment-reproduction.md) | 새 환경 재현 방식과 커밋-증거 연결 | Accepted | 2026-12-19 | phase6-reproduction |
