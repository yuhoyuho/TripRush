# Experiment phase0-runtime-validation

PROJECT_PLAN 14.2절의 8개 실행 검증을 대표 픽스처와 최소 실행 경로로 확인한 기록이다. 판정과 증거 목록은 `validation.json`, 결정은 `docs/adr/0001~0005`에 있다.

## 재현

```bash
cd spikes/phase0
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew --console=plain clean test   # Docker 필요, 84건
./gradlew dependencies --configuration runtimeClasspath
docker run -d --name triprush-phase0-wiremock --cpus 1 --memory 512m -p 18080:8080 \
  -v "$PWD/wiremock:/home/wiremock:ro" wiremock/wiremock:3.13.2
k6 run --summary-export ../../docs/experiments/phase0/k6-summary.json k6/arrival-rate-smoke.js
```

하네스 게이트 `phase0-fixtures`(`scripts/verification/phase0-fixtures`)가 같은 테스트를 실행하고 JUnit XML을 판정한다.

## 환경

macOS 26.6.2(arm64), Temurin 21.0.10, Gradle 8.14.5, Docker 29.5.2(linux/arm64), `mysql:8.4.13`, `wiremock/wiremock:3.13.2`, k6 v2.0.0. 저장소에 커밋이 없어 작업 트리 기준으로 실행했다. 이미지 다이제스트는 `images.txt`에 있다.

## 결과

| 검증 | 결과 | 주요 수치·발견 |
|---|---|---|
| dependencies | 3/3, 잠금·체크섬·OSV | 해석 버전이 14.1절 BOM 값과 일치. 체크섬 변조 시 빌드 실패. OSV 0건 |
| module-boundary | 7/7 | 빈 허용 목록은 `offer → catalog` 거부, 생략은 제한 없음, 순환·internal 참조 검출 |
| mysql-jpa-flyway | 7/7 | CHECK 3819는 Spring이 분류하지 않음. Hikari 260ms, 쿼리 제한 1,029ms(서버 종료), 소켓 제한 뒤 서버 쿼리 지속 |
| http-client | 10/10 | 풀 30ms·연결 53ms·응답 432ms. 기본 재시도·압축·요청별 설정 대체·스트림 닫기 소비 발견 |
| request-deadline | 6/6 | 단계 시한, 큐 포화 거부, 만료 작업 I/O 미시작, 늦은 결과 폐기와 잔여 작업 종료 |
| resilience-combination | 7/7 | OPEN 물리 호출 0, HALF_OPEN 허용권 불변, 무시 예외 1회 반환, 동시 20 중 4 실행 |
| contract-fixture-cache | 42/42 | 정상 5·위반 11 픽스처 판정, 같은 키 로딩 1회(비교군 30회) |
| instrumentation | 2/2, k6 | 지표 91계열, 기본 클라이언트 논리 3 → 도달 6, k6 300/300 드롭 0 |

## 해석

계약·값·실행 경로를 구현에 넘길 수 있다. 한계가 있는 3개 항목은 ADR-0002·0003·0005에 범위와 후속 Phase를 적었다. 성능 수치는 스모크 실행값이며 9.5절 가설 판정에 쓰지 않는다.
