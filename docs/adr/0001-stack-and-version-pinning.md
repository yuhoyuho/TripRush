# ADR-0001: 후보 스택과 버전 고정, 재현성 통제

- Status: Accepted
- Date: 2026-12-12
- Deciders: 프로젝트 소유자 lyh(2026-12-12 검토 승인), Claude Code(초안·실행 검증)
- 관련: PROJECT_PLAN 14.1, 14.2 `dependencies`, `module-boundary` · 증거 `docs/experiments/phase0/`

## Context

14.1절은 Boot 4.1 계열과 같은 Boot 패치를 참조하는 Modulith 2.1 계열을 후보로 두고, 실제 해석 버전·체크섬·이미지를 Phase 0에서 확정하라고 요구한다. 3.5 계열은 OSS 지원이 끝났다. Gradle 8.14는 Java 24 이하에서 실행되므로 호스트 기본 JDK(25)와 빌드 JDK를 분리해야 한다. ArchUnit은 Boot·Modulith BOM이 버전을 관리하지 않는다.

## Decision

다음 조합을 고정하고 `spikes/phase0`에서 컴파일·컨텍스트 기동·전체 검증 84건을 실행했다.

| 항목 | 고정값 | 고정 방식 |
|---|---|---|
| JDK | Temurin 21.0.10+7 LTS | Gradle toolchain `languageVersion 21`, `vendor ADOPTIUM`. 산출 바이트코드 major 65 검사 |
| Gradle | 8.14.5 | Wrapper `distributionSha256Sum=6f74b601…e854` |
| Spring Boot · Framework | 4.1.3 · 7.0.11 | Boot Gradle plugin과 `SpringBootPlugin.BOM_COORDINATES` platform |
| Spring Modulith | 2.1.3 | `spring-modulith-bom:2.1.3` platform |
| ArchUnit | 1.4.2 | Modulith가 해석하는 버전과 같은 값을 `archunit-junit5`에 명시 |
| Hibernate · Connector/J · HikariCP · Flyway | 7.4.15.Final · 26.10.0 · 7.0.2 · 12.4.0 | Boot BOM. `flyway-mysql`은 Core와 같은 12.4.0 |
| Caffeine · HttpClient 5 · Micrometer · Jackson | 3.2.4 · 5.6.5 · 1.17.3 · 3.1.8 | Boot BOM |
| Resilience4j | 2.4.0 Core(`circuitbreaker`, `bulkhead`) | 직접 좌표. Boot 스타터와 AOP는 사용하지 않음 |
| 테스트 | Testcontainers 2.0.5, WireMock 3.13.2 standalone, JUnit Jupiter 6.0.3 | BOM 또는 직접 좌표 |
| 이미지 | `mysql:8.4.13@sha256:32e5836c…c378`, `wiremock/wiremock:3.13.2@sha256:0d4ecb3e…61b3` (linux/arm64) | 태그와 다이제스트 기록 |
| k6 | v2.0.0 | 실행 환경 기록 |
| 앱 실행 이미지(Phase 1 추가) | `eclipse-temurin:21.0.10_7-jre@sha256:ff65ff0d43c73d2b675eb4b758665a5cb487e7df127436a9979f8172c144c819` (linux/arm64) | 빌드 toolchain과 같은 Temurin 21.0.10+7. `perf/compose.yaml`에서 다이제스트로 고정 |
| 관측 이미지(Phase 5 추가) | `prom/prometheus:v3.13.7@sha256:51c6c8c4b7866c76507995b1a16559e32ea8e96a75f77aba60d681ff40a973b9`, `grafana/grafana:13.3.3@sha256:0446304a3080a17bd1a795e37471547791d04ca3a72f40279013202e04a61e64` (linux/arm64) | 2026-12-16 GitHub 공식 릴리스 확인. Prometheus는 패치가 이어지는 3.13 계열(최신 3.17.0은 2026-12-11 출시), Grafana는 13.4.0(2026-12-08 출시) 대신 패치 누적된 13.3.3. 실험 스택 전용, `perf/compose.yaml`에서 다이제스트로 고정 |

모든 구성에 Gradle dependency locking(`gradle.lockfile`)과 SHA-256 dependency verification(`gradle/verification-metadata.xml`, 305 component)을 적용한다.

## Alternatives

- Boot 3.5.x: 기존 확정 버전이 없고 OSS 지원이 종료돼 채택하지 않는다.
- Resilience4j Spring Boot 스타터: Boot 4 스타터의 2.4.0 BOM 누락 이슈가 있고, 애노테이션 프록시는 조합 순서와 허용권 반환을 드러내기 어렵다(ADR-0004).
- WireMock 비-standalone 아티팩트: Boot 4의 Jetty·Jackson 계열과 충돌할 수 있어 shaded standalone을 사용한다.
- 의존성 잠금 없이 BOM만 사용: 전이 의존성 변경을 리뷰 없이 받게 되므로 채택하지 않는다.

## Consequences

- `dependencyInsight` 결과가 14.1절의 BOM 관리값과 모두 일치했다(`docs/experiments/phase0/dependency-insight.txt`).
- 체크섬을 바꾸면 `Dependency verification failed`로 빌드가 실패한다(`checksum-tamper.txt`, exit 1).
- OSV 공개 취약점 DB에서 잠금된 173개 좌표의 취약점은 0건이었다(`osv-scan.json`, 조회 시각 기록). 공식 Spring 보안 공지는 채택 직전과 버전 변경 때 다시 확인한다.
- 의존성 추가·버전 변경은 `--write-locks`와 `--write-verification-metadata sha256` 갱신을 같은 변경에 포함해야 하며, 이 ADR을 갱신하거나 대체한다.
- Gradle 데몬은 JDK 21에서 실행한다. 호스트 기본 JDK가 25이므로 검증 스크립트가 `JAVA_HOME`을 21로 지정한다.
