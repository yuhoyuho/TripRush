# Phase 6 새 환경 재현 기록

- **실행:** `python3 perf/reproduction.py` (2026-12-22 23:25–23:38 KST, 751s)
- **재현한 커밋:** `3a097fc` (측정 도구 지적 4건을 고친 커밋. 코드 입력 222개 파일의 SHA-256을 `reproduction.json`의 `code_inputs`에 기록)
- **검증 gate:** `phase6-reproduction` → `Phase6ReproductionEvidenceTest`(태그 `reproduction-evidence`)
  - 현재 트리의 코드 입력이 기록과 같은지 확인한다.
  - 게이트 JUnit XML과 성능 원본의 SHA-256, 판정 일치, 검사 16건, 정리 상태, 포트폴리오 문서의 링크를 대조한다.
- **설계:** [ADR-0007](../../adr/0007-fresh-environment-reproduction.md). 사용 방법은 [실행·장애 재현 가이드](../../REPRODUCTION.md)에 있다.

## 새 환경의 조건

| 항목 | 기록 |
|---|---|
| 코드 | `git clone --no-local`로 저장소 밖 임시 디렉터리에 복제한 뒤 `3a097fc`로 detached checkout. 작업 트리 깨끗함, `build/` 없음 |
| Gradle | 빈 `GRADLE_USER_HOME`. 배포판과 의존성 357 MB를 다시 받고 `verification-metadata.xml`로 검증 |
| Compose | 프로젝트 `triprush-perf`의 컨테이너·볼륨·네트워크 0개에서 시작, 종료 뒤 다시 0개 |
| 이미지 | 5개 모두 다이제스트 고정. 실행 중 이미지 ID가 다이제스트와 일치(`live.containers`) |
| 호스트 | macOS(Darwin 25.6.0) arm64 10코어 16 GiB, Docker 29.5.2(VM 10 CPU / 7.75 GiB), Compose 5.1.3, Temurin 21.0.10, k6 v2.0.0, AC 전원 |

마스킹: 복사한 JUnit XML, 로그, 실행 기록의 로컬 경로와 계정 이름은 해시를 계산하기 **전에** `$WORK`, `$HOME`, `$USER`로 바꿨다.

## 1. 필수 회귀 (커밋 `3a097fc`의 게이트 9개)

| 게이트 | 테스트 | 실패·오류·Skip | 시간 |
|---|---|---|---|
| unit | 95 | 0 | 56.3s |
| integration | 89 | 0 | 46.3s |
| critical | 98 | 0 | 16.0s |
| phase0-fixtures | 84 | 0 | 28.9s |
| phase1-baseline | 3 | 0 | 3.2s |
| phase2-resilience | 8 | 0 | 3.5s |
| phase3-cache | 12 | 0 | 39.0s |
| phase4-concurrency | 20 | 0 | 14.9s |
| phase5-performance | 12 | 0 | 3.8s |
| **합계** | **421** | **0** | |

Phase 1–5 증거 게이트는 클론에 들어 있는 커밋된 기록을 새 환경에서 다시 대조한 것이다. JUnit XML 원본은 `junit/<게이트>/`, 로그 끝부분은 `logs/`에 있다.

## 2. 대표 성능 시나리오 (Phase 5와 같은 규칙, 1회)

목표 조합(cg4 순차, 캐시 ON, 시한 1000/850/550ms), R = 110 req/s, 워밍업 60s + 측정 180s. Phase 5 러너(`perf/performance.py`)를 그대로 썼다. 원본은 `performance/`에 있다.

| 시나리오 | 값 | Phase 6 | Phase 5 (r1 / r2 / r3) | 차이 |
|---|---|---|---|---|
| normal | p50 | 54.7ms | 54.7 / 54.8 / 54.8ms | −0.1ms |
| | p95 | 201.2ms | 201.5 / 201.2 / 201.6ms | −0.1% (중앙값 대비) |
| | p99 | 205.1ms | 205.2 / 205.1 / 205.1ms | 같음 |
| | 달성률 / 드롭 | 110.01/s / 0 | 110.00–110.01/s / 0 | — |
| | HTTP 성공률 / 유효 요금 제공률 | 100% / 99.86% | 100% / 99.84–99.93% | 범위 안 |
| | Bulkhead 거부 | 27 | 17 / 14 / 32 | 범위 안 |
| recheck | p50 / p95 | 3.2ms / 102.9ms | 3.2–3.4ms / 102.7–103.0ms | 0.0% |
| | `CONFIRMED` / `PRICE_CHECK_UNAVAILABLE` | 33.02% / 66.98% | 33.07–33.16% / 66.84–66.93% | 범위 밖 0.05%p |
| | 해제 → CLOSED / 재장애 → OPEN | 0.8s / 1.6s | 0.9–1.6s / 0.2–1.4s | 2s 표본 해상도 안. Phase 6은 장애 호출 완료 시각 기준 |
| | 서킷 타임라인 | CLOSED → 60.4s OPEN → 120.8s CLOSED → 181.6s OPEN | 같은 순서 | 같음 |

| 9.5 가설 | 기준 | Phase 6 | Phase 5 | 판정 일치 |
|---|---|---|---|---|
| 정상 상세 p95 | ≤ 500ms | 201.2ms 지지 | 지지 | 예 |
| 정상 HTTP 성공률 | ≥ 99.9% | 100% 지지 | 지지 | 예 |
| 정상 유효 요금 제공률 | ≥ 99% | 99.86% 지지 | 지지 | 예 |
| 정상 드롭 | 0 | 0 지지 | 지지 | 예 |

두 실행 모두 Phase 5 유효성 규칙을 통과했다(시작 1분 부하 4.00·4.86, k6 CPU 약 0.1코어, 자원 표본 89개씩, 자원 반환 0.2s).

**환경과 차이의 해석.** 지연 차이는 0.3ms 이내다. 같은 호스트, 같은 컨테이너 자원 상한, 다이제스트가 같은 이미지라서 생긴 결과이고, "다른 머신"에서도 값이 같다는 근거는 아니다. p95 약 201ms는 모의 제휴사 200ms 등급(상위 5%)에서 온다. 그래서 다른 CPU에서도 p95는 이 등급에 걸릴 가능성이 크다. 반면 p50과 2R 이상의 포화 지점은 CPU와 스케줄링에 따라 달라질 수 있다.

## 3. Compose 스택의 API·장애·관측 검사 (16/16 통과)

성능 실행 뒤 앱을 목표 조합으로 다시 만들고(빈 캐시, 서킷 CLOSED), 요청 5건으로 워밍업한 뒤 순서대로 실행했다. 제휴사 시도 수는 요청 전후 `/actuator/prometheus` 카운터 증분이다.

| 검사 | 결과 | 제휴사 물리 시도 |
|---|---|---|
| 상세 정상 | `200`, `AVAILABLE`, `partial=false`, 금액 문자열 | offers 1 |
| `guests=9` / 체크아웃 ≤ 체크인 | `400 INVALID_REQUEST` + `OUT_OF_RANGE` / `MUST_BE_AFTER_CHECK_IN` | 0 / 0 |
| 없는 숙소 | `404 STAY_NOT_FOUND` | 0 |
| 재확인, 표시 240000 / 230000 | `200 CONFIRMED` / `200 PRICE_CHANGED INCREASED`, `currentPrice 240000.00 KRW` | recheck 1 / 1 |
| 재확인, `roomId` 누락 | `400 INVALID_REQUEST` + `roomId REQUIRED` | 0 |
| 제휴사 503: 상세 30건 | 모두 `200` + `offers UNKNOWN` + `partial=true`, 최대 6ms, offers 서킷 OPEN | 6 (서킷 차단 24) |
| 제휴사 503: 재확인 20건 | 모두 `503 PRICE_CHECK_UNAVAILABLE`, recheck 서킷 OPEN | 8 (서킷 차단 12) |
| 503 해제 → 복구 | 10.5s HALF_OPEN, 12.9s 두 서킷 CLOSED, 정상 응답 | — |
| 제휴사 2s 지연: 상세 8건 | 모두 `offers UNKNOWN`, 438–451ms(응답 제한 425ms에서 절단) | — |
| 지연 해제 → 정상 | 0.1s(느린 호출 8건으로는 서킷이 열리지 않음, 최소 10건) | — |
| MySQL 중지 | 상세·재확인 모두 `503 STAY_DATA_UNAVAILABLE`(261·296ms) | **0** |
| MySQL 재시작 | 2.7s 뒤 정상 상세 | — |
| Prometheus | `up{job="triprush"} = 1` | — |
| Grafana | 대시보드 "TripRush — 상세·재확인 성능과 복원력" 25개 패널 | — |

## 4. 정리

`docker compose down -v --remove-orphans` 뒤 프로젝트 컨테이너·볼륨·네트워크가 0개였다. 임시 클론과 Gradle 홈은 삭제했다.

## 재현 중 발견하고 고친 것

1. **의존성 검증 메타데이터 누락(제품 빌드 결함).** 첫 실행은 빈 Gradle 홈에서 `Dependency verification failed`로 시작조차 하지 못했다. BOM의 `.module`과 부모 POM 36개의 체크섬이 없었기 때문이다. 개발 환경에서는 캐시 때문에 보이지 않았다. 36개를 Maven Central 원본과 대조한 뒤 추가했다(커밋 `75b76ac`, 자세한 내용은 ADR-0007).
2. **러너 집계 오류(재현 도구 결함).** 두 번째 실행에서 새 r1이 클론에 있던 Phase 5의 r2·r3과 섞여 집계됐다. 실행 자체는 유효했지만 기록으로 쓰지 않았다. 성능 실행 전에 클론의 기존 실행 기록을 비우도록 고쳤다.
3. **로컬 경로·계정 이름 노출.** 세 번째 실행의 JUnit XML과 로그에 임시 디렉터리, 홈 경로, 계정 이름이 남았다. 해시를 계산하기 전에 마스킹하도록 러너를 고치고 다시 실행했다.
4. **증거 파일의 줄 끝 공백.** 네 번째 실행의 원본 JUnit XML(Testcontainers 로그)과 로그에 줄 끝 공백이 있어 `git diff --check`(하네스 `diff` 검사)에 걸렸다. 마스킹 단계에서 줄 끝 공백과 끝 빈 줄을 지우도록 고치고 다시 실행했다. 이 실행이 Phase 6 완료 때(커밋 `75b76ac`) 기록이었다.
5. **다시 재현할 수 없는 구조(Codex 리뷰).** Phase 6 파일이 커밋에 들어간 뒤에는 러너의 코드 입력에 Phase 6 파일이 포함돼 증거 테스트와 어긋났다. 또 `unit`이 `reproduction-evidence`를 실행해, 새 커밋의 클론에서 이전 증거로 실패했다. 진단 실행은 기록된 증거를 덮어썼고, 러너 자체는 해시로 고정되지 않았다. 네 가지를 고친 후속 커밋 `ec61ff2`를 다시 재현했다. 첫 시도는 배터리 전원이라 성능 단계의 유효성 규칙에서 멈췄고, AC 연결 뒤 다시 실행했다.
6. **측정 도구의 미해결 지적 4건.** 생성 키 조회, 동시 호출 지연의 시작점, 자원 표본 0의 안정 판정, 장애 주입 시각을 고쳤다([AI 코드 리뷰 기록](../../AI_REVIEW.md)). 코드 입력이 바뀌었으므로 고친 커밋 `3a097fc`를 다시 재현했고, 이것이 이 문서의 기록이다.

진단 실행(`--skip-gates --skip-perf`)은 증거에 넣지 않았다. 그 실행에서 러너의 재확인 금액 기대값 오류(`"240000"` 대 실제 `"240000.00"`)를 찾아 고쳤다.

## 한계

- 같은 Mac 호스트에서 한 재현이다. 물리적으로 다른 머신이나 CI 러너에서의 성능은 확인하지 않았다.
- Docker 이미지는 로컬 캐시에서 왔다. 다이제스트가 같으므로 내용은 같지만, 레지스트리에서 새로 받는 경로 자체는 확인하지 않았다.
- 대표 시나리오는 1회씩만 돌렸다. 회차 간 분포는 Phase 5의 3회 기록을 기준으로 삼았다.
- latency·stress·spike·mix 시나리오는 다시 돌리지 않았다. Phase 5 기록의 증거 게이트만 새 환경에서 다시 대조했다.
