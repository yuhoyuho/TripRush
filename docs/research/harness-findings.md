# TripRush 조사와 설계 검증

조사 기록과 재확인 2026-12-09~10 (KST). 작업 시작 시 기준 기획서는 `PROJECT_PLAN.md`였다. 하네스 설정과 Phase Registry 초안도 함께 있었고 실행기가 빠져 있었다. TripRush는 상세 조회와 가격·재고 **재확인**을 모의 제휴사 대상으로 제공하는 포트폴리오다. 실제 예약·홀드·재고 쓰기·결제·회원·인증·실제 제휴사는 MVP 범위 밖이다. 단일 Spring MVC 인스턴스, MySQL 소유 테이블 두 개, 동기 모듈 호출이 기준이다. 활성 숙소 20,000건과 리뷰 요약 16,000건은 실험용 시드다. 고정 유입률 R과 운영 트래픽은 각각 측정 대기와 미정이다. 외부 의존성 버전은 기획서의 후보이며 저장소에 애플리케이션 소스, Wrapper, 빌드, CI, Compose가 아직 없다.

## 조사 범위와 종료 기준

1. 우선순위 높음. 가격·판매 및 DB 무결성, 모듈 경계, HTTP/JDBC 시간 제한과 정리, 서킷·Bulkhead 경합. 공식 명세와 해당 태그 코드/테스트를 대조해 실패 및 완료 기준을 확정한다. 배포 조합의 실행 검증은 14.2의 증거가 필요하다.
2. 우선순위 높음. Claude Code Hook 권한·재진입·복원, ECC 중복, 상태 트랜잭션. 공식 명세, 설치본, 격리 실행의 일치를 기준으로 확인한다.
3. 우선순위 보통. Caffeine의 로딩·예외, 부하 실험의 해석. 검증 가능한 가정만 고른다. 분산 확장은 수요 증거가 생기면 조사한다.

ego-browser 2.2.1 실제 브라우저로 Hook 명세, MySQL CHECK, Modulith 검증·태그 소스, Caffeine 태그 테스트, SQLite 트랜잭션을 확인했다. 공개 URL만 Codex Web와 HTTPS로 열어 릴리스·태그 소스와 테스트를 확인했다. 로컬 ECC 설치본은 파일로 읽었다. 참조 구현의 소스는 복사하지 않았다.

| ID / 판정 | 출처·버전·위치 / 신뢰도 | 발견, 적용 조건 및 남은 검증 |
|---|---|---|
| H01 · ADOPT | [Hook 명세](https://code.claude.com/docs/en/hooks)와 2.1.339 CLI, 높음 | UserPromptSubmit과 SessionStart 컨텍스트는 안내, PreToolUse 명시 deny와 Stop block은 런타임 제어다. PostCompact 출력은 모델에 추가되지 않는다. `stop_hook_active` 재진입 분기 및 독립 실행 증거는 Hook 테스트와 live로 확인한다. |
| H02 · ADAPT | [Skill 명세](https://code.claude.com/docs/en/skills), [Permission 명세](https://code.claude.com/docs/en/permissions), 로컬 ECC 2.2.3의 `hooks/hooks.json`, `posttooluse-dispatcher.js`, `observe.sh`, 높음 | ECC 설치본은 도구 관찰·Skill 호출 추적·세션 평가·비용 기능과 Hook을 제공한다. 설치본에서 로컬 관찰 디스패처가 돌아간 것을 합성 실세션 관찰 파일 생성으로 확인했다. 프로젝트는 Task 단위 gate 결과·후속 피드백만 기록한다. 관찰 프로필/스토리지 및 Instinct 자동 분석은 로컬 런타임에서 따로 확인한다. 사용자와 같은 OS 권한은 완전한 격리 경계를 만들 수 없다. |
| H03 · ADOPT | [SQLite Transaction](https://www.sqlite.org/lang_transaction.html), [Atomic Commit](https://www.sqlite.org/atomiccommit.html), 로컬 SQLite 3.54.1, 높음 | 로컬 파일의 `BEGIN IMMEDIATE`로 작업 상태·승격·롤백 커밋을 직렬화한다. I/O 검증은 트랜잭션 밖에서 실행하고 저장 전 작업/소스 버전을 검사한다. 네트워크 공유 드라이브는 범위 밖이다. |
| R01 · ADOPT | [Modulith 2.1 검증](https://docs.spring.io/spring-modulith/reference/2.1/verification.html), [2.1.3 ApplicationModule](https://github.com/spring-projects/spring-modulith/blob/2.1.3/spring-modulith-api/src/main/java/org/springframework/modulith/ApplicationModule.java#L40-L65), [실제 구조 테스트](https://github.com/spring-projects/spring-modulith/blob/2.1.3/spring-modulith-core/src/test/java/org/springframework/modulith/core/ApplicationModulesUnitTests.java#L68-L82), 높음 | 기본 OPEN과 빈 허용 목록은 의미가 다르며 내부 패키지와 순환을 검사한다. 금지 의존성, 내부 경계 및 순환을 검출하는 TripRush fixture가 별도로 필요하다. |
| R02 · ADAPT | [MySQL 8.4 CHECK](https://dev.mysql.com/doc/refman/8.4/en/create-table-check-constraints.html), [Connector/J](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-networking.html), 높음 | CHECK는 UNKNOWN을 허용하고 AUTO_INCREMENT 열 참조에 제약이 있다. SQL 모드·콜레이션·NULL·경계·UTC를 실 DB에서 검증하고, 풀 반환과 서버 쿼리 종료는 별개로 측정한다. Flyway/이미지 조합 미확정. |
| R03 · ADAPT | [Apache HttpClient 5.6 Classic](https://hc.apache.org/httpcomponents-client-5.6.x/migration-guide/migration-to-classic.html), [Spring Framework v7.0.11 테스트](https://github.com/spring-projects/spring-framework/blob/v7.0.11/spring-web/src/test/java/org/springframework/http/client/HttpComponentsClientHttpRequestFactoryTests.java#L82-L175), 높음 | 업스트림 테스트는 요청 팩토리 설정 및 병합을 검사한다. 엔드투엔드 시한, 느린 본문, 풀 반환은 별도 검증이다. HTTP 대기 상한과 잔여 I/O 종료를 구분한다. 선택 패치의 양성/경합 동작은 확인 대기다. |
| R04 · ADAPT | [Resilience4j v2.4.0 상태 머신](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-circuitbreaker/src/main/java/io/github/resilience4j/circuitbreaker/internal/CircuitBreakerStateMachine.java#L176-L224), [HALF_OPEN/ignore 테스트](https://github.com/resilience4j/resilience4j/blob/v2.4.0/resilience4j-circuitbreaker/src/test/java/io/github/resilience4j/circuitbreaker/internal/CircuitBreakerStateMachineTest.java#L655-L744), 높음 | 무시 예외가 현재 상태에 권한을 반환한다. 선행 Bulkhead 거부는 서킷 표본을 건드리지 않는다. 단일 라이브러리 테스트는 TripRush의 두 데코레이터 조합/상태 전이를 보증하지 않는다. 명령적 조합을 유지하고 제어된 경합으로 확인한다. |
| R05 · ADAPT | [Caffeine Population](https://github.com/ben-manes/caffeine/wiki/Population), [v3.2.4 Cache API](https://github.com/ben-manes/caffeine/blob/v3.2.4/caffeine/src/main/java/com/github/benmanes/caffeine/cache/Cache.java), [동일 키 경쟁 테스트](https://github.com/ben-manes/caffeine/blob/v3.2.4/caffeine/src/jctoolsTest/java/com/github/benmanes/caffeine/cache/KeyAtomicityTest.java), 높음 | 동일 키 원자성은 단일 인스턴스 범위다. 인용 테스트의 경쟁 작업은 ConcurrentMap put이다. Cache.get 성공·예외·다른 키·재확인 캐시 우회는 독립 픽스처로 확인한다. Caffeine과 Resilience4j 라이선스는 Apache-2.0이다. |
| R06 · DEFER / REJECT | [기획서 §13](../../PROJECT_PLAN.md#13-기술-도입-및-확장-기준), 설계 판단 | 다중 인스턴스 캐시 일관성, 매핑 저장소, Virtual Thread는 증거에 따라 DEFER. 현 MVP에 브로커·마이크로서비스 도입은 REJECT. |
| R07 · UNRESOLVED | [기획서 §14](../../PROJECT_PLAN.md#14-phase-0-확정-항목과-검증-상태), [Modulith 2.1.3 릴리스](https://github.com/spring-projects/spring-modulith/releases/tag/2.1.3), 높음(릴리스 존재) | 정확한 의존성 해석·지원/보안 조합, 시간 제한·취소, 초기 제한/풀, Compose 이미지와 계측은 실행 대기다. 최종 후보를 버전 숫자만 보고 변경할 이유는 없다. 채용 공고는 기술 근거로 사용하지 않았다. |

## Planning Gate와 추적

| 결정 | 기존 설계 / 변경·비용·잔여 위험 | 범위와 검증 / 승인 |
|---|---|---|
| KEEP R01·R02 | 4개 모듈과 MySQL·Flyway. 공용 모델은 단기 비용이 작지만 경계를 약화한다. | §3·4 유지. 허용/금지 구조 테스트 및 MySQL 계약. 승인 대상 변경 없음. |
| REFINE R02–R04 | 작업 시한·계측은 잘 정의되어 있으나 비슷한 증거의 혼용 가능성. 표준화한 케이스로 준비 비용을 조금 늘려 실패 재현성을 확보한다. | §14.4에 경합·판정 근거와 단계별 증거를 추가. 계획 보완 범위. |
| REFINE H01–H03 | 설계/업무 Phase와 하네스 bootstrap 승인 경계 명확화. 모델 안내만 사용하면 검증 누락을 구별하기 어렵고, 별도 에이전트 서버·DB는 초기 유지비가 커진다. | §14.4 → `CLAUDE.md`, 프로젝트 Hook, Phase registry/검증, SQLite 학습 → 자동 테스트와 live smoke. |
| KEEP/REFINE R05 | 단일 인스턴스 Caffeine을 유지하고 로딩 관찰 단위를 명시한다. 분산 락은 비용 대비 요구가 없다. | §7·14.4 → Phase 3 회귀. |
| DEFER R06 / UNRESOLVED R07 | 확장 요구와 후보 실측 전 확정 보류. 실행 검증을 생략하면 Phase 1 설계 전제와 자원 안전성을 확인할 수 없다. | Phase 0에서 §14.2 증거 필요. REPLACE 및 현재 승인 대기 설계 없음. 스택·핵심 요구 변경은 승인 필요. |

하네스에 필요한 연구 판단은 확보됐다. 제품 기술 후보의 런타임 미확정은 Phase 1 진입을 막으며 프로젝트 하네스 bootstrap과 분리된다.


## 하네스 반영 추적

| Finding | 반영 및 검증 |
|---|---|
| H01 | `.claude/settings.json` → `harness.py`의 작업 등록·쓰기 제한·종료 상태 → 가짜 이벤트 테스트 및 Claude 2.1.339 합성 실세션. |
| H02 | `policy.py`의 런타임 설치 후보 → Claude CLI의 실제 Skill 목록과 `PostToolUse`의 호출 증거 대조. ECC의 도구 관찰과 TripRush의 Task 증거는 별도 집계. |
| H03 | `store.py`의 로컬 트랜잭션, `learning.py`의 버전 검증과 승격 → 동시 작업 제한·SQLite 롤백·다음 세션 안내 확인. |
| R01–R05 | `PROJECT_PLAN.md` 3.3·14.4절과 `.claude/rules/application.md` → Phase Registry 및 후속 격리·회귀 명세. 제품 실측은 Phase 0의 14.2절에 남아 있다. |
| R06–R07 | 기획서 13–14절의 범위와 승인 경계 유지 → 미구성 제품 게이트와 Phase 선행 조건 검사. |

진입 차단 이슈는 후보 조합의 실제 테스트와 타임아웃·풀 해제 실측이다. 메모리·성능 수치는 현재 가정으로만 사용한다. 브로커·Redis/다중 인스턴스, 운영 계정 구조는 현재 하네스에 추가할 근거가 없다. Modulith의 `ApplicationModule.java` 링크를 2.1.3의 실제 API 모듈로 수정했다.
