# 실행·장애 재현 가이드

TripRush를 직접 띄워 API를 호출하고, 제휴사 장애와 DB 장애를 재현하고, 회귀 테스트와 성능 실험을 다시 실행하는 방법이다. 모든 명령은 저장소 루트에서 실행한다.

## 1. 준비물

| 도구 | 기록에 쓴 버전 | 비고 |
|---|---|---|
| JDK | Temurin 21.0.10 | `TRIPRUSH_JAVA21_HOME`으로 지정하거나 macOS `java_home -v 21`로 찾는다 |
| Docker | Docker Desktop(Engine 29.x), Compose v2 | 앱·MySQL·WireMock·Prometheus·Grafana 5개 컨테이너. 이미지는 다이제스트 고정([ADR-0001](adr/0001-stack-and-version-pinning.md)) |
| k6 | v2.0.0 | 성능 실험에만 필요 |
| Python | 3.11 이상 | 실험 러너. 표준 라이브러리만 쓴다 |
| 네트워크 | Maven Central, Gradle 배포판 | 첫 빌드에서 의존성을 받고 `gradle/verification-metadata.xml`의 SHA-256으로 검증한다 |

포트: 앱 `18080`, WireMock 관리 API `18089`, Prometheus `127.0.0.1:19090`, Grafana `127.0.0.1:13000`.

## 2. 한 번에 재현하기 (Phase 6 기록을 만든 명령)

```bash
python3 perf/reproduction.py
```

이 명령은 `git HEAD`를 저장소 밖 임시 디렉터리에 새로 클론하고 빈 Gradle 홈에서 다음을 순서대로 실행한다.

1. 필수 게이트 9개(unit, integration, critical, phase0-fixtures, phase1–5)
2. 대표 성능 시나리오 2개(normal, recheck)를 Phase 5와 같은 규칙으로 1회씩
3. Compose 스택에서 API 계약·장애·관측 검사 16건
4. `docker compose down -v`와 정리 확인

결과는 `docs/experiments/phase6/reproduction.json`에 남는다. 약 15–20분 걸린다. 작업 트리의 코드가 HEAD와 다르면 시작하지 않는다(커밋된 코드만 재현한다). 설계 근거는 [ADR-0007](adr/0007-fresh-environment-reproduction.md), 실행 결과는 [Phase 6 기록](experiments/phase6/README.md)에 있다.

## 3. 스택을 직접 띄우기

### 3.1 빌드·시드·기동

```bash
python3 -c "import sys; sys.path.insert(0, 'perf'); import baseline; baseline.prepare()"
```

`baseline.prepare()`는 다음을 한다.

- `./gradlew bootJar`로 jar를 만들어 `build/perf/app.jar`에 둔다.
- 숙소 20,000개·리뷰 요약 16,000개 시드(seed 20261212)와 제휴사 매핑 CSV를 만든다.
- Compose 프로젝트를 볼륨까지 지운 뒤 다시 띄우고, 시드를 넣고, 상세 조회 한 건으로 확인한다.

이 상태의 앱은 **기본 설정**이다(비교군 1: 캐시 OFF, 서킷·Bulkhead OFF, 시한 5s). 포트폴리오의 최종 구성(목표 조합)으로 바꾸려면 앱만 다시 만든다.

```bash
TRIPRUSH_PERF_PROFILE=cg4 TRIPRUSH_PERF_CACHE_ENABLED=true \
TRIPRUSH_PERF_DETAIL_OVERALL=1000ms TRIPRUSH_PERF_PRICE_CHECK_OVERALL=850ms TRIPRUSH_PERF_SUPPLIER_STAGE=550ms \
docker compose -f perf/compose.yaml up -d --force-recreate --no-deps app
```

목표 조합은 목표 HTTP 제한(임대 25ms·연결 50ms·응답 425ms), 연산별 Circuit Breaker, 공유 Bulkhead 12, 순차 실행, 상세 캐시 ON(5분·10,000), 시한(상세 1,000ms·재확인 850ms·제휴사 단계 550ms)이다.

### 3.2 API 호출

```bash
# 숙소 상세: 숙소 정보 + 객실 요금·재고 + 리뷰 요약
curl -s 'http://localhost:18080/stays/1/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2'

# 가격·재고 재확인: 표시 가격과 제휴사 현재 가격 비교(캐시 우회)
curl -s -X POST http://localhost:18080/stays/1/price-check -H 'Content-Type: application/json' -d '{
  "roomId":"room-1","rateId":"rate-1","checkIn":"2027-01-15","checkOut":"2027-01-17","guests":2,
  "displayedPrice":{"amount":"240000","currency":"KRW","basis":"TOTAL_INCL_TAX_FEES"}}'
```

| 요청 | 기대 응답 |
|---|---|
| 상세, 정상 | `200`, `offers.status=AVAILABLE`, `partial=false`, `price.amount`는 문자열 |
| 재확인, 표시 가격 240000 | `200 CONFIRMED`, `currentPrice.amount="240000.00"` |
| 재확인, 표시 가격 230000 | `200 PRICE_CHANGED`, `direction=INCREASED` |
| `guests=9` | `400 INVALID_REQUEST`, `violations=[{field:guests, code:OUT_OF_RANGE}]`, 제휴사 호출 0 |
| 없는 숙소 `/stays/999999/detail` | `404 STAY_NOT_FOUND`, 제휴사 호출 0 |

전체 계약은 [API 명세](API_SPEC.md)에 있다.

## 4. 장애 재현

WireMock 관리 API로 우선순위 1 매핑을 넣어 기존 지연 등급 매핑을 덮어쓴다. 아래 결과는 목표 조합(3.1) 기준이다.

### 4.1 제휴사 503 → 부분 응답과 서킷 OPEN

```bash
curl -s -X POST http://localhost:18089/__admin/mappings -H 'Content-Type: application/json' -d '{
  "priority":1,
  "request":{"method":"ANY","urlPathPattern":"/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/(offers|price-check)"},
  "response":{"status":503}}'

for i in $(seq 101 130); do
  curl -s -o /dev/null -w '%{http_code} ' "http://localhost:18080/stays/$i/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2"
done; echo
curl -s http://localhost:18080/actuator/prometheus | grep -E '^triprush_supplier_(circuit_state|resilience_rejections_total)'
```

- 상세는 모두 `200`이고 `offers.status=UNKNOWN`, `items=[]`, `partial=true`다. 숙소 정보와 리뷰는 그대로 나온다. 모르는 가격을 가격으로 만들지 않는다.
- 재확인은 `503 {"status":"UNAVAILABLE","code":"PRICE_CHECK_UNAVAILABLE"}`다.
- 실패 10건(최소 호출 수)이 쌓이면 서킷이 OPEN(`circuit_state=1`)이 된다. 그 뒤 요청은 HTTP 없이 끝난다(`reason="circuit_open"` 거부 증가). Phase 6 기록에서는 상세 30건 중 물리 시도 6건, 차단 24건이었다.

### 4.2 복구 → HALF_OPEN → CLOSED

```bash
curl -s -X POST http://localhost:18089/__admin/mappings/reset
```

OPEN 대기 10s가 지나면 HALF_OPEN 시험 3건이 나가고, 성공하면 CLOSED가 된다. Phase 6 기록에서는 해제 뒤 12.9s에 두 연산 모두 CLOSED였다.

### 4.3 제휴사 지연 2초 → 시한 절단

```bash
curl -s -X POST http://localhost:18089/__admin/mappings -H 'Content-Type: application/json' -d '{
  "priority":1,
  "request":{"method":"GET","urlPathPattern":"/supplier/v1/stays/sup-[0-9a-f]{12}-l[0-9]{3}/offers"},
  "response":{"status":200,"fixedDelayMilliseconds":2000}}'
curl -s -o /dev/null -w '%{http_code} %{time_total}s\n' 'http://localhost:18080/stays/301/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2'
curl -s -X POST http://localhost:18089/__admin/mappings/reset
```

응답 제한 425ms에서 호출이 끊겨 상세가 약 0.44s에 `offers UNKNOWN`으로 돌아온다(본문은 끊긴 뒤라 비워 둬도 된다). 지연이 응답 전체를 끌고 가지 않는다. 느린 호출이 10건 넘게 쌓이면 서킷이 열려 그 뒤로는 수 ms에 끝난다.

### 4.4 DB 중단 → 503, 제휴사 미호출

```bash
docker compose -f perf/compose.yaml stop mysql
curl -s 'http://localhost:18080/stays/5001/detail?checkIn=2027-01-15&checkOut=2027-01-17&guests=2'
docker compose -f perf/compose.yaml start mysql
```

필수 숙소 조회가 실패하면 두 API 모두 `503 STAY_DATA_UNAVAILABLE`이고, 제휴사 HTTP 시도는 0건이다. MySQL을 다시 켜면 약 1–2s 안에 정상 응답으로 돌아온다. 캐시에 있는 숙소는 DB 없이도 상세를 줄 수 있으므로, 처음 조회하는 숙소 ID로 확인한다.

## 5. 관측

- Grafana: <http://localhost:13000> (익명 읽기 전용). 기본 대시보드 "TripRush — 상세·재확인 성능과 복원력"에 25개 패널이 있다. 서킷 상태, 제휴사 차단, 상세 응답 상태, 지연 분위수, 풀·스레드를 본다.
- Prometheus: <http://localhost:19090>. 앱은 5s 간격으로 수집된다.
- 앱 지표 원본: <http://localhost:18080/actuator/prometheus>

## 6. 회귀 테스트

각 게이트 스크립트는 JUnit XML을 넘길 디렉터리를 요구한다.

```bash
for gate in unit integration critical phase0-fixtures phase1-baseline phase2-resilience phase3-cache \
            phase4-concurrency phase5-performance phase6-reproduction; do
  dir=$(mktemp -d); TRIPRUSH_JUNIT_DIR=$dir scripts/verification/$gate || echo "FAIL $gate"
done
```

| 게이트 | 내용 | Docker |
|---|---|---|
| `unit` | 도메인·애플리케이션·구조 테스트, 증거 대조 | 불필요 |
| `integration` | Testcontainers MySQL 8.4.13, WireMock, HTTP API | 필요 |
| `critical` | PROJECT_PLAN 10절 핵심 회귀 | 필요 |
| `phase0-fixtures` | `spikes/phase0` 기술 검증 84건 | 필요 |
| `phase1`–`phase5` | 각 Phase 실험 기록과 원본 k6 요약 대조 | 일부 |
| `phase6-reproduction` | 이 문서 2절 재현 기록 대조, 문서 링크 확인 | 불필요 |

계층과 태그는 [테스트 전략](TEST_STRATEGY.md)에 있다.

## 7. 성능 실험 다시 돌리기

| Phase | 명령 | 시간 | 기록 |
|---|---|---|---|
| 1 기준선·R 탐색 | `python3 perf/baseline.py` | 약 30분 | `docs/experiments/phase1/` |
| 2 장애 대응 비교군 1–4 | `python3 perf/resilience.py [--resume]` | 수 시간 | `docs/experiments/phase2/` |
| 3 캐시 | `python3 perf/cache.py` | 약 30분 | `docs/experiments/phase3/` |
| 4 순차/병렬 | `python3 perf/concurrency.py` | 약 1시간 | `docs/experiments/phase4/` |
| 5 성능(6 시나리오 × 3회) | `python3 perf/performance.py [--only normal,recheck] [--reps 1]` | 약 75분 | `docs/experiments/phase5/` |

- 러너는 AC 전원, 저전력 모드 OFF, 1분 부하 6 이하가 아니면 시작하지 않거나 기다린다. 노트북 절전·배터리 스로틀링이 결과를 무효로 만든 경험 때문이다([Phase 1 무효 시도](experiments/phase1/README.md)). 장시간 실행에는 `caffeinate -i`를 함께 쓴다.
- 러너는 기존 기록을 덮어쓴다. 기록을 보존하려면 커밋한 뒤 실행하거나 Phase 5의 `--smoke DIR`(진단용, 증거 아님)을 쓴다.

## 8. 정리

```bash
docker compose -f perf/compose.yaml down -v --remove-orphans
```
