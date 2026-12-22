# ADR-0007: 새 환경 재현 방식과 커밋-증거 연결

- Status: Accepted
- Date: 2026-12-19
- Deciders: 프로젝트 소유자 lyh(Phase 6 진행 지시, 중간 커밋 승인), Claude Code(구현·실측)
- 관련: PROJECT_PLAN 11 Phase 6, 14.4 · [ADR-0001](0001-stack-and-version-pinning.md)(버전 고정) · 증거 `docs/experiments/phase6/`, gate `phase6-reproduction`

## Context

Phase 6 완료 조건은 "새 환경에서 Compose 실행, 핵심 API와 장애 재현, 해당 커밋의 전체 필수 회귀 및 대표 성능 시나리오 재실행"이다. 14.4절은 "근거가 연결된 재현 명령"을 요구한다. 그런데 Phase 1–5 증거는 모두 개발 작업 트리 하나에서 만들어졌다. 그래서 다음 두 가지가 확인되지 않은 상태였다.

- 증거가 가리키는 코드가 지금의 코드인지
- 개발 환경의 캐시(Gradle 의존성, 빌드 산출물, Docker 볼륨)가 결과를 가리고 있지 않은지

이 프로젝트에는 별도의 물리 머신이나 CI 러너가 없다. ADR-0001은 입력(버전·다이제스트·잠금 파일)을 고정한다. 이 ADR은 그 입력으로 결과를 다시 얻는 절차를 정한다.

## Decision

1. **재현 단위는 커밋이다.** `perf/reproduction.py`는 작업 트리가 아니라 `git HEAD`를 `git clone --no-local`로 저장소 밖 임시 디렉터리에 복제해서 실행한다. 작업 트리의 코드 입력(`src`, `perf`, `scripts/verification`, `spikes`, `gradle`, 빌드 파일)이 HEAD와 다르면 시작하지 않는다.
2. **"새 환경"의 정의(같은 호스트 안에서 통제할 수 있는 범위):**
   - 빈 `GRADLE_USER_HOME`. Gradle 배포판과 모든 의존성을 다시 받고 `gradle/verification-metadata.xml`로 검증한다.
   - 빌드 산출물 없음(`build/`, `spikes/phase0/build/`).
   - Compose 프로젝트 `triprush-perf`의 컨테이너·볼륨·네트워크가 0개인 상태에서 시작한다. 끝나면 `down -v` 뒤 다시 0개인지 확인한다.
   - Docker 이미지는 다이제스트로 고정돼 있어(ADR-0001) 로컬 캐시에서 와도 같은 이미지다. 실행 기록에 컨테이너별 이미지와 이미지 ID를 남긴다.
3. **재현 범위:**
   - 그 커밋의 필수 게이트 9개 전부(unit, integration, critical, phase0-fixtures, phase1–5)
   - Phase 5 대표 시나리오 2개(normal, recheck)를 같은 규칙으로 1회씩 실행한다. Phase 5와 **같은 판정**이 나오는지 비교한다. 지연 값이 같을 필요는 없고, 차이는 환경과 함께 설명한다.
   - Compose 스택에서 API 계약 7건, 장애 7건(제휴사 503·지연·복구, DB 중단·복구), 관측 2건
4. **커밋-증거 연결:** 기록에 재현한 커밋과 코드 입력 파일 전부의 SHA-256을 남긴다. `Phase6ReproductionEvidenceTest`는 현재 트리의 파일 목록과 해시가 기록과 같을 때만 통과한다. 코드가 바뀌면 증거는 자동으로 무효가 된다. 비교에서 빼는 파일은 Phase 6 자체가 추가하는 세 개(러너, 게이트 스크립트, 증거 테스트)뿐이다.

## 재현에서 찾은 결함과 조치

첫 실행은 빈 Gradle 홈에서 빌드 설정 단계부터 실패했다(`Dependency verification failed`). 원인은 `verification-metadata.xml`에 BOM의 Gradle 모듈 메타데이터(`.module`)와 부모 POM 36개 항목이 **없는** 것이었다. 체크섬 불일치가 아니라 누락이다. 개발 환경에서는 이미 받아 둔 캐시를 다시 검증하지 않아 드러나지 않았다.

- 조치: 새 클론에서 `--write-verification-metadata sha256`로 다시 만들었다. 추가 36건, 기존 체크섬 변경·삭제 0건이다. 새 jar나 새 버전은 없다.
- 첫 사용 신뢰(TOFU)를 피하려고 추가한 36개 파일을 모두 `repo1.maven.org`에서 직접 받아 SHA-256을 대조했다. 36/36 일치했다.
- 커밋 `75b76ac`에 이 수정만 담았다. 재현 러너가 커밋을 클론하므로 Phase 완료 전 중간 커밋이 필요했고, 소유자 승인을 받았다.

## Alternatives

- **작업 트리를 그대로 실행:** 캐시와 미커밋 변경이 결과에 섞인다. 이번 결함도 찾지 못했을 것이다.
- **CI(GitHub Actions)에서 재현:** "다른 환경"에 가장 가깝다. 다만 공유 러너는 CPU 성능이 고르지 않아 Phase 5 유효성 규칙(1분 부하, 전원 조건)을 지킬 수 없다. 게이트 재실행만 CI로 옮기는 것은 후속 후보다.
- **Docker 이미지 캐시까지 비우기:** 다이제스트 고정이라 결과가 바뀌지 않는다. 같은 호스트의 다른 프로젝트 이미지까지 지우게 되어 하지 않았다.

## Consequences

- `python3 perf/reproduction.py` 하나로 누구나 다시 실행할 수 있다(JDK 21, Docker, k6, 네트워크 필요). 약 15–20분이 걸린다.
- 남는 한계: 재현은 같은 Mac 호스트에서 했다. CPU·메모리·Docker Desktop이 같으므로 "다른 머신"에서의 성능 차이는 이 기록으로 말할 수 없다. 그래서 지연 값이 아니라 판정(가설 지지 여부, 복구 순서, 계약)을 재현 기준으로 삼았다.
- 코드를 바꾸면 이 증거가 실패한다. 그때는 `perf/reproduction.py`를 다시 실행해야 한다.
  - 러너는 코드 입력에서 빠지는 대신 `runner.sha256`으로 고정된다. 판정·비교·마스킹 규칙을 바꿔도 다시 재현해야 한다.
  - 다시 재현할 때 순환 의존이 생기지 않도록 `reproduction-evidence`는 `unit`에서 제외하고 `phase6-reproduction`에서만 실행한다. 새 커밋의 클론에서 unit이 이전 증거와 비교해 실패하면 새 증거를 만들 수 없기 때문이다. 같은 이유로 Phase 6 파일은 커밋에 포함된 뒤에도 코드 입력에서 제외한다.
  - 진단 실행(`--skip-gates`, `--skip-perf`)은 `build/phase6-diagnostic/`에만 쓴다. 기록된 증거는 건드리지 않는다.
