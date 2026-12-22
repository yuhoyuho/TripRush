# TripRush

숙소 상세 조회와 객실 가격·재고 재확인을 위한 여행 상품 백엔드다. 숙소 정보, 객실 요금·재고, 리뷰 요약을 한 응답으로 제공한다. 외부 제휴사가 느려지거나 실패해도 아는 정보는 부분 응답으로 주고, **모르는 가격을 가격처럼 보이지 않게** 하는 것이 핵심 계약이다.

목표는 기능 수보다 "장애·부하에서의 동작을 측정으로 설명할 수 있는 백엔드"다. 장애 대응, 캐시, 동시성 선택을 모두 같은 부하·같은 환경의 반복 실험으로 비교했다. 마지막으로 새 환경에서 같은 결론이 나오는지 재현했다.

## 한눈에 보기

| 항목 | 내용 |
|---|---|
| 스택 | Java 21, Spring Boot 4.1.3(Spring MVC), MySQL 8.4.13 + Flyway, Caffeine, Resilience4j 2.4.0, Apache HttpClient 5, Spring Modulith 2.1.3 |
| 구조 | 단일 Gradle 모듈러 모놀리스. `detail → catalog, review, offer`만 허용(Modulith·ArchUnit으로 검사) |
| 검증 도구 | JUnit 5, Testcontainers, WireMock(모의 제휴사), k6, Prometheus, Grafana, Docker Compose |
| API | `GET /stays/{id}/detail`, `POST /stays/{id}/price-check` ([명세](docs/API_SPEC.md)) |
| 테스트 | 게이트 10개. unit 94 · integration 89 · critical 98 · Phase 0 기술 검증 84 · Phase 1–6 증거 대조 |
| 실험 | Phase 1–5 유효 부하 실행 82회(기준선 3 · 장애 41 · 캐시 6 · 동시성 14 · 성능 18), 셀당 3회 반복, 원본 k6 요약과 SHA-256으로 연결 |

## 측정으로 내린 결정

| 질문 | 측정 결과 | 결정 |
|---|---|---|
| 제휴사가 2초 늦어지면? | 상세 p95 **2,055ms → 438ms(timeout) → 7ms(+서킷)**. 장애 중 물리 호출 75–91% 감소 | timeout + Circuit Breaker + Bulkhead 12 |
| 캐시가 무엇을 바꾸나? | 인기 숙소 집중에서 숙소 DB 로딩 **−96.7%**, 동시 만료 SELECT 30 → 1회. 지연은 변화 없음(임계 경로가 제휴사) | 캐시 ON, 원자적 로딩 |
| 리뷰·객실 조회를 병렬화하면? | 정상 부하 차이 0.4–1.2ms(변동 폭 안), 스레드 +28·CPU +15%. 리뷰가 100ms 느릴 때만 p99 −103ms | **순차 유지**, 병렬은 프로파일로 보존 |
| 최종 구성의 한계는? | R=110 req/s 안정, p95 201ms, 성공률 100%. 2R에서 병목은 CPU(8% 이하)가 아니라 제휴사 Bulkhead 12 | 과부하 신호 = 유효 요금 제공률·`bulkhead_full` |
| 다른 환경에서도 같은가? | 새 클론·빈 캐시에서 게이트 9개 통과, 대표 시나리오 판정 동일. 그 과정에서 **개발 캐시가 가리던 의존성 검증 누락 36건**을 찾아 고침 | [ADR-0007](docs/adr/0007-fresh-environment-reproduction.md) |

자세한 수치와 해석은 [성능 비교 보고서](docs/PERFORMANCE_REPORT.md)에 있다.

## 아키텍처

```mermaid
flowchart LR
    client["클라이언트"] --> detail
    subgraph app["TripRush (Spring Boot)"]
        detail["detail<br/>API · 오케스트레이션 · 요청 시한"]
        catalog["catalog<br/>숙소 · Caffeine"]
        review["review<br/>리뷰 요약"]
        offer["offer<br/>제휴사 · 가격 비교 · Bulkhead → Circuit Breaker"]
        detail --> catalog & review & offer
    end
    catalog --> db[("MySQL")]
    review --> db
    offer -->|"DB 트랜잭션 밖"| supplier["제휴사 API<br/>(WireMock)"]
```

- **요청 시한:** 상세 1,000ms 안에서 숙소 200ms, 리뷰 150ms, 제휴사 550ms 단계로 나눈다. 진행 중 HTTP 호출도 남은 예산에 맞춰 끊는다.
- **부분 응답:** 제휴사가 실패하면 `offers.status=UNKNOWN`, `partial=true`로 숙소·리뷰만 준다. 필수 숙소 조회가 실패하면 제휴사를 부르지 않고 `503`이다.
- **재확인:** 상세 캐시를 우회해 현재 판매 상태를 읽고, 세금·필수 수수료 포함 총액과 통화로 비교한다(`CONFIRMED`/`PRICE_CHANGED`/`SOLD_OUT`).

모듈 규칙, 트랜잭션 경계, 요청 흐름 시퀀스는 [아키텍처 문서](docs/ARCHITECTURE.md)에 있다.

## 실행

준비물: JDK 21, Docker, (성능 실험 시) k6.

```bash
# 빌드 → 시드 20,000건 → MySQL·WireMock·앱·Prometheus·Grafana 기동
python3 -c "import sys; sys.path.insert(0, 'perf'); import baseline; baseline.prepare()"

curl -s 'http://localhost:18080/stays/1/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2'
open http://localhost:13000   # Grafana 대시보드

docker compose -f perf/compose.yaml down -v
```

전체 재현(새 클론, 회귀 게이트 9개, 대표 성능 시나리오, API·장애 검사 16건)은 명령 하나다.

```bash
python3 perf/reproduction.py
```

장애 주입(제휴사 503·지연, DB 중단)과 게이트별 실행 방법은 [실행·장애 재현 가이드](docs/REPRODUCTION.md)에 있다.

## 문서

| 문서 | 내용 |
|---|---|
| [프로젝트 기획서](PROJECT_PLAN.md) | MVP 범위, 계약, Phase와 완료 기준 |
| [아키텍처](docs/ARCHITECTURE.md) | 모듈 경계, 트랜잭션, 다이어그램 |
| [API 명세](docs/API_SPEC.md) · [제휴사 API](docs/SUPPLIER_API_SPEC.md) | 공개 계약과 모의 제휴사 계약 |
| [도메인 규칙](docs/DOMAIN_RULES.md) · [데이터 모델](docs/DATA_MODEL.md) | 판단 순서, 금액·상태 규칙, 스키마 |
| [복원력 정책](docs/RESILIENCE_POLICY.md) · [캐시 정책](docs/CACHE_POLICY.md) | timeout·서킷·Bulkhead·시한, 캐시 값과 근거 |
| [테스트 전략](docs/TEST_STRATEGY.md) · [성능 계획](docs/PERFORMANCE_PLAN.md) | 테스트 계층과 게이트, 실험 설계 |
| [ADR](docs/adr/README.md) | 의사결정 기록 7건 |
| [성능 비교 보고서](docs/PERFORMANCE_REPORT.md) | Phase 1–6 결과 요약 |
| [실행·장애 재현 가이드](docs/REPRODUCTION.md) | 실행, 장애 주입, 회귀, 실험 재실행 |
| [AI 코드 리뷰 기록](docs/AI_REVIEW.md) | Codex 리뷰 24건과 처리 결과 |
| 실험 기록 [0](docs/experiments/phase0/README.md) · [1](docs/experiments/phase1/README.md) · [2](docs/experiments/phase2/README.md) · [3](docs/experiments/phase3/README.md) · [4](docs/experiments/phase4/README.md) · [5](docs/experiments/phase5/README.md) · [6](docs/experiments/phase6/README.md) | Phase별 조건, 원본, 판정 |

## 개발 방식: Claude Code 하네스

이 저장소는 Claude Code로 개발했다. 변경 요청은 하네스가 Task로 등록하고, 실제 변경 경로로 위험도를 다시 판정해 맞는 검사(diff, unit, integration, critical, Phase 게이트)를 통과해야 완료된다. 기획서·검증 스크립트 같은 보호 경로는 사용자가 자기 터미널에서 승인한 범위만 바꿀 수 있다. 변경이 있는 턴이 끝나면 Codex가 diff를 읽기 전용으로 리뷰하고, Claude가 타당한 지적을 반영한다. 지적과 처리 결과는 [AI 코드 리뷰 기록](docs/AI_REVIEW.md)에, 하네스 동작은 [하네스 운영 문서](docs/HARNESS.md#claude-턴-종료-후-codex-리뷰)에 있다.

## 한계

- 실험은 Apple Silicon Mac 한 대에서 했다(부하 생성기와 시스템 공존). 절대 지연 값은 환경에 따라 다르고, 재현 기준은 판정이다.
- 제휴사는 WireMock 모의 구현이다(고정 지연 등급·고정 가격).
- 예약, 재고 쓰기, 결제, 인증은 MVP 범위 밖이다.
- 부분 반영으로 남은 측정 도구 지적 2건은 [AI 코드 리뷰 기록](docs/AI_REVIEW.md#phase-6에서의-처리)에 후속 과제로 남겼다.
