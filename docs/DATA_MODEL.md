# Data Model

PROJECT_PLAN 4절의 확정 모델을 DDL·Flyway·시드 기준으로 관리한다. 검증된 마이그레이션 원본(`spikes/phase0/.../V1__create_catalog_and_review.sql`)을 Phase 1에서 `src/main/resources/db/migration/`으로 그대로 옮겼다. 제약은 `StaySchemaContractTest`, `ReviewSummaryIntegrationTest`가 운영 후보 MySQL에서 다시 검증한다.

## 테이블

| 테이블 · 소유 | 컬럼과 제약 | 인덱스 |
|---|---|---|
| `stays` · `catalog` | `id BIGINT AUTO_INCREMENT PK`, `name VARCHAR(200) NOT NULL`, `description TEXT NOT NULL`, `sale_status VARCHAR(16) NOT NULL`, `time_zone VARCHAR(64) NOT NULL`, `created_at`/`updated_at DATETIME(6) NOT NULL`, `CHECK (CAST(sale_status AS BINARY) IN (CAST('ACTIVE' AS BINARY), CAST('INACTIVE' AS BINARY)))` | PK만 사용 |
| `stay_review_summaries` · `review` | `stay_id BIGINT PK, FK → stays(id) ON DELETE RESTRICT`, `review_count BIGINT NOT NULL CHECK (>= 0)`, `average_rating DECIMAL(3,2) NULL`, `updated_at DATETIME(6) NOT NULL`, `CHECK ((review_count = 0 AND average_rating IS NULL) OR (review_count > 0 AND average_rating IS NOT NULL AND average_rating BETWEEN 1.00 AND 5.00))` | PK만 사용 |

요금·재고·예약 테이블은 만들지 않는다. 영속 제휴사 매핑(`supplier_stay_mappings`)은 4.2절의 조건이 생길 때 별도 마이그레이션으로 추가한다.

## 데이터 불변식

| 불변식 | 보장 위치 | Phase 0 확인 |
|---|---|---|
| `stays.id`는 1 이상 | DB 생성 ID, 외부 입력은 양의 signed 64비트만 허용, 명시 ID 시드는 양수 검증 | 생성 ID 양수 |
| 판매 상태는 정확히 `ACTIVE`/`INACTIVE` | 바이너리 CHECK | 소문자·후행 공백·혼합 대소문자·빈 값·NULL 거부 |
| 리뷰 수 0 ↔ 평점 NULL, 1건 이상 ↔ 1.00~5.00 | CHECK(`IS NOT NULL` 명시) | 5개 경계 거부, 정상 2개 허용 |
| 숙소별 요약 최대 1행 | PK `stay_id` | 중복 거부 |
| 요약이 참조하는 숙소 삭제 불가 | FK RESTRICT | 삭제 거부 |
| 시각은 UTC 마이크로초 | `Instant` ↔ `DATETIME(6)`, 세션 시간대 UTC | JVM Asia/Seoul에서 `2026-12-20 00:00:00.123456` 왕복 |

## 연결과 오류 매핑

- JDBC URL: `jdbc:mysql://…/triprush?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`. Hibernate `jdbc.time_zone=UTC`, `ddl-auto=validate`.
- CHECK 위반은 MySQL 오류 3819(SQLState HY000)이며 Spring 7이 분류하지 않는다. 쓰기 경로가 생기면 3819를 무결성 위반으로 매핑한다(ADR-0003). FK 위반(1451/1452)과 PK 중복(1062)은 `DataIntegrityViolationException`으로 번역된다.

## Flyway

- 파일 규칙 `V{n}__{snake_case}.sql`, 적용된 파일은 수정하지 않고 새 버전으로 변경한다.
- 운영 후보 이미지 `mysql:8.4.13`에서 Flyway 12.4.0 + `flyway-mysql` 적용과 `validate`를 통합 테스트로 확인한다. H2는 사용하지 않는다.

## 시드와 픽스처

| 데이터셋 | 내용 | 관리 |
|---|---|---|
| 경계값 픽스처 | 판매 상태·리뷰 경계, 요약 없는 숙소, 비활성 숙소 | 통합 테스트가 테스트마다 정리 후 삽입 |
| 성능 기본 데이터 | 활성 숙소 20,000건(ID 1~20,000), 리뷰 요약 16,000건(0건 153), seed 20261212 | `perf/seed/generate_seed.py` → `build/perf/`. seed·파일 SHA-256은 `docs/experiments/phase1/seed-manifest.json` |
| 검증 전용 | 비활성·미등록 매핑·품절 숙소 | 성능 데이터와 분리 |
| 제휴사 매핑 | `stayId → supplierStayId` 고정 CSV, 두 ID는 서로 변환 불가(성능 데이터는 무작위 48비트 ID + 지연 등급 접미사) | `triprush.supplier.mapping-location`. 기본 `classpath:supplier/stay-mappings.csv`, 테스트 `supplier/api-test-mappings.csv`, 성능 `build/perf/stay-mappings.csv`. 잘못된 행·중복은 기동 실패 |

시드 변경 시 실행 전 캐시를 비우고, 실험 기록에 seed·규모·ID 집합을 남긴다.
