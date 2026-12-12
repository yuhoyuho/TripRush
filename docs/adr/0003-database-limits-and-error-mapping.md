# ADR-0003: DB 시간 제한·UTC 왕복과 제약 오류 매핑

- Status: Accepted
- Date: 2026-12-12
- Deciders: 프로젝트 소유자 lyh(2026-12-12 검토 승인), Claude Code(초안·실행 검증)
- 관련: PROJECT_PLAN 4.1, 4.3, 6.1, 14.2 `mysql-jpa-flyway` · 증거 `docs/experiments/phase0/junit/TEST-com.triprush.spike.catalog.internal.MysqlJpaFlywayTest.xml`

## Context

4.1절 제약은 MySQL 8.4에서 바이너리 비교와 NULL 평가를 확인해야 하고, Flyway 공식 지원 목록에는 8.4가 명시돼 있지 않다. 6.1절은 Hikari 획득 제한(최소 250ms), 초 단위 쿼리 제한과 소켓 제한의 차이를 실행으로 구분하라고 요구한다.

## Decision

1. `mysql:8.4.13` 이미지에서 Flyway 12.4.0 + `flyway-mysql`로 `V1__create_catalog_and_review.sql`을 적용한다. 판매 상태 CHECK는 `CAST(sale_status AS BINARY) IN (...)`로 정확한 두 리터럴만 허용한다.
2. 시간 값은 `Instant` ↔ `DATETIME(6)` UTC로 저장한다. JDBC URL에 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`, Hibernate `jdbc.time_zone=UTC`를 둔다. JVM 시간대를 Asia/Seoul로 둔 테스트에서 마이크로초까지 UTC로 왕복했다.
3. CHECK 위반(MySQL 오류 3819, SQLState HY000)은 Spring 7이 `DataIntegrityViolationException`으로 번역하지 않고 `UncategorizedSQLException`으로 남긴다. 애플리케이션 오류 변환은 벤더 코드 3819를 명시적으로 무결성 위반으로 매핑한다. FK 위반은 기존 번역을 따른다.
4. Hikari `connectionTimeout`은 250ms를 하한으로 둔다. 포화 시 260ms에 `SQLTransientConnectionException`이 발생했다.
5. 쿼리 제한은 `Statement.setQueryTimeout`(초 단위)을 사용한다. 1초 제한은 1,029ms에 `SQLTimeoutException`을 냈고 서버 쿼리가 종료됐으며 연결은 유효했다.
6. `socketTimeout`은 클라이언트 대기만 끊는다. 500ms 제한 뒤 연결은 무효가 됐지만 서버의 `SLEEP` 쿼리는 계속 실행됐다. 소켓 제한을 서버 작업 종료 수단으로 쓰지 않는다.

## Alternatives

- H2 호환 검증: MySQL CHECK·collation·시간 의미를 증명하지 못하므로 사용하지 않는다(10절).
- 일반 문자열 CHECK: 기본 collation에서 `active`나 후행 공백 값을 허용할 수 있다.
- 오류 메시지 문자열 매칭: 버전·로캘에 취약하므로 벤더 코드를 사용한다.

## Consequences

- 판매 상태 `active`, `ACTIVE `(후행 공백), `Inactive`, `UNKNOWN`, 빈 문자열, NULL이 모두 거부됐다. 리뷰 요약의 0건+평점, 1건 이상+NULL, 0.99, 5.01, 음수, 미존재 숙소 FK, 중복 PK, 참조 중 숙소 삭제가 거부됐다.
- 캐시 우회 재확인 조회는 JPA 프로젝션(`findSaleState`)으로 DB를 읽고 트랜잭션을 끝낸다. 호출 후 활성 트랜잭션 없음과 활성 연결 0을 확인했다.
- 한계(`VALIDATED_WITH_LIMITS`): 소켓 장애 뒤 서버 쿼리 종료는 보장되지 않으며, 네트워크 단절 주입(컨테이너 일시 정지 등)은 Phase 2·4의 잔여 작업 실험에서 수행한다. Flyway의 MySQL 8.4 지원은 공식 목록이 아니라 이 실행 결과에 근거한다.
