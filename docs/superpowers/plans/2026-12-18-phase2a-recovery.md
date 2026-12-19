# Phase 2a 미확정 승인 복구 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 결제사 조회와 복구 작업자로 SENDING·UNKNOWN 승인 시도를 확정하고(T03 응답 유실, T04 TX 실패), 유효 기한 계약으로 "결제사에 도착하지 않은 시도"를 증명해 FAILED로 닫는다.

**Architecture:** Mock A가 승인 기록을 자기 DB(`mockpg`)에 영속화하고, requestId 행 하나로 승인·조회·유효 기한 판정을 원자적으로 확정한다. 앱은 TX1에서 Attempt와 함께 `recovery_task`를 만들고, TX2와 복구 작업자가 같은 결과 반영 로직(`AttemptResultApplier`)을 쓴다. 작업자는 한 건씩 선점(짧은 TX) → 조회(TX 밖) → 반영(짧은 TX)한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0(webmvc, data-jpa, jdbc, validation, flyway), MySQL 9.7, Flyway, Spring `RestClient`(JDK HttpClient), Testcontainers 2.0.5(공유 `Network`), JUnit 5, AssertJ

**Spec:** `docs/superpowers/specs/2026-12-18-phase2a-recovery-design.md`(이하 "설계 §n") + `docs/spec/decisions.md`. 설계 리뷰: `docs/superpowers/reviews/2026-12-18-phase2a-recovery-design-review.md`.

## Global Constraints

- 코드 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 모든 커밋 메시지 마지막 줄: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`
- Spring Boot 4.x·Jackson 3(`tools.jackson.*`)·Testcontainers 2.x API를 쓴다. 이름이 3.x 예제와 다르면 Context7이나 jar 메타데이터로 확인한다. Lombok 금지.
- 결제사 호출(승인·조회)은 DB 트랜잭션 밖에서 한다. 호출 중 DB 락을 들고 있지 않는다.
- 락 순서: Payment → Leg → Attempt → recovery_task. TX2와 작업자 반영이 같은 순서를 쓴다. **작업자 선점 트랜잭션은 recovery_task만 잠근다.** 조회 요청과 알림에 필요한 Attempt·Leg·Payment는 잠금 없는 일반 SELECT로 읽는다(기존 `findForUpdateById` 재사용 금지). 선점자가 작업 행을 쥔 채 Attempt 잠금을 기다리면, Attempt를 잠그고 작업 행을 기다리는 TX2와 순환 대기가 생기기 때문이다.
- 확정 근거는 검증을 통과한 APPROVED/DECLINED(금액 일치)와 `WINDOWED` 시도의 `NOT_FOUND_FINAL`뿐이다. 나머지(NOT_FOUND, PENDING, 조회 실패, 금액 불일치, `LEGACY`의 NOT_FOUND_FINAL)는 미확정이다. 복구 중 새 승인을 보내지 않는다.
- 금액은 `Money`만. 시각은 주입된 `Clock`에서 트랜잭션마다 한 번 읽는다. Attempt `created_at`과 `requestedAt`은 마이크로초로 절삭한다.
- authToken, 예외 메시지, 요청 본문, 결제사 응답 값(extTxId, declineCode, 금액)은 로그와 오류 응답에 남기지 않는다. 로그에는 ID, 상태, 사유 코드, 횟수, 경과 시간만 넣는다.
- 스키마는 Flyway로만 바꾼다. 앱은 `V3`부터, V1·V2는 수정하지 않는다. Mock DB는 Mock 자체 Flyway로 관리한다.
- 수치(설계 §5): 유효 기한 기본 5분, 만료 조건 `now - requestedAt > window`, SENDING lease 10초(기존), 조회 간격 5초 → 15초 → 1분 → 5분(상한), jitter ±20%, 장기 미확정 알림 30분.
- 다음 조회 시각 (jitter는 **조회 후 재예약에만** 적용한다. 최초 예약 두 가지는 정확한 값이다):

  | 기준 시점 | 다음 조회까지 |
  |---|---|
  | TX2 Unknown (`retry_count` 0 유지) | 5초 |
  | TX2 미실행 (TX1이 만든 최초 예약) | SENDING lease 만료 = 생성 후 10초 |
  | 조회 미확정 1회째 (증가 후 `retry_count` 1) | 15초 × jitter |
  | 2회째 (`retry_count` 2) | 60초 × jitter |
  | 3회째 이후 (`retry_count` ≥ 3) | 300초 × jitter (상한) |

  결정적 테스트는 jitter 계수를 1.0으로 고정한다.
- 빌드 명령은 프로젝트 루트(`/Users/choeseongang/IdeaProjects/payment-lab`)에서 `./gradlew`. 앱 집중 테스트는 `./gradlew :test --tests '...'`, Mock 테스트는 `./gradlew :mock-gateway:test --tests '...'`. Docker가 실행 중이어야 한다.

## Review Focus

1. **`LEGACY` 시도가 `NOT_FOUND_FINAL`을 받을 때** → FAILED가 되면 안 되고 UNKNOWN·원장 0·같은 주문 409를 유지한다. Task 7 `legacyNotFoundFinalStaysUnknown`.
2. **조회 결과의 금액이 Attempt와 다를 때** → 원장도 FAILED도 만들지 않고 `AMOUNT_MISMATCH`로 남긴다. Task 7 `amountMismatchStaysUnknown`.
3. **lease가 만료돼 다른 작업자가 확정한 뒤 이전 작업자의 결과가 도착할 때** → 상태·재예약 값·원장이 바뀌지 않는다. Task 7 `staleWorkerResultIsDiscarded`.
4. **조회 응답이 깨졌거나(형식·타입·필드 충돌·잘못된 UTF-8) 너무 크거나 본문이 멈출 때** → 조회 실패로 미확정을 유지한다. Task 6.
5. **기한 경계에서 같은 requestId로 승인과 조회가 동시에 올 때** → "조회는 NOT_FOUND_FINAL인데 승인은 APPROVED" 조합이 나오지 않는다. Task 2 `approvalRowWinsRace`, `notProcessedRowWinsRace`.

계획 리뷰(`docs/superpowers/reviews/2026-12-18-phase2a-recovery-plan-review.md`)에서 추가로 고정한 실패 모드: 선점 버전이 커밋 버전과 어긋나 정상 반영이 거부됨(Task 7 H-1), 선점과 TX2의 교착(Task 7 H-2), LEGACY의 NOT_SENT 직접 전이(Task 4 M-2), 스케줄러가 실제로 돌지 않음(Task 7 M-4).

---

## 파일 구조

```
mock-gateway/
  build.gradle.kts                              # jdbc, flyway, mysql 드라이버, testcontainers
  src/main/resources/application.yml            # datasource, authorization-window, clock-control
  src/main/resources/db/migration/V1__mock_authorization.sql
  src/main/java/com/mockpg/
    AuthorizationStore.java                     # 메모리 → JDBC, requestId 행 원자 판정
    AuthorizationController.java                # requestedAt, 기한 밖 410
    InquiryController.java                      # GET /v1/authorizations/{requestId}
    MockClock.java                              # 조정 가능한 Mock 시계
    AdminController.java                        # stats(inquireCalls 추가), reset, clock
docker-compose.yml                              # mock-gateway-a에 DB 연결 환경 변수
src/main/resources/db/migration/V3__recovery.sql
src/main/java/com/paymentlab/
  payment/domain/{AttemptStatus(+NOT_SENT), GatewayContract, FailureEvidence,
                  PaymentAttempt, PaymentLeg, Payment}.java
  payment/application/{AttemptResultApplier, RecoveryScheduling,
                       PaymentPreparation, PaymentCompletion}.java
  gateway/port/{InquiryRequest, InquiryResult, AuthorizationRequest(+requestedAt), PaymentGateway}.java
  gateway/adapter/HttpPaymentGateway.java       # inquire, 응답 크기 상한
  recovery/domain/{RecoveryTask, RecoveryTaskState, RecoveryOutcome}.java
  recovery/infrastructure/RecoveryTaskRepository.java
  recovery/application/{RecoveryTaskService, RecoveryClaimer, ClaimedTask, RecoveryApplier,
                        RecoveryBackoff, RecoveryJitter, RecoveryProperties, RecoveryWorker}.java
  recovery/worker/RecoveryScheduler.java
src/test/java/com/paymentlab/
  support/{IntegrationTest, MockGatewayClient, TestTime, MutableClock}.java
  ...각 Task의 테스트
```

---

### Task 1: Mock 영속화, 요청 시각, 유효 기한, 시계 조정

**Files:**
- Modify: `mock-gateway/build.gradle.kts`, `mock-gateway/src/main/resources/application.yml`, `mock-gateway/src/main/java/com/mockpg/{AuthorizationStore,AuthorizationController,AdminController}.java`, `docker-compose.yml`
- Modify (앱 최소 연결 — 커밋마다 전체 빌드가 통과하도록): `src/main/java/com/paymentlab/gateway/port/AuthorizationRequest.java`(requestedAt), `src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java`(`GatewayRequest`에 requestedAt), `src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java`(`createdAt()` 접근자 추가 — 현재 없음), `src/main/java/com/paymentlab/payment/application/PaymentPreparation.java:94`(`requestedAt = attempt.createdAt()`), `src/test/java/com/paymentlab/gateway/port/AuthorizationRequestTest.java:12`(생성자, 마스킹 검증에 requestedAt 포함), `src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java:36,241`(생성자 두 곳, 요청 본문에 requestedAt ISO-8601 단언), `src/test/java/com/paymentlab/support/{IntegrationTest,MockGatewayClient}.java`(공유 `Network`, Mock DB 환경 변수, `Stats.inquireCalls`). 구현 전 `grep -rn 'new AuthorizationRequest(' src`로 호출부를 다시 확인한다
- Create: `mock-gateway/src/main/resources/db/migration/V1__mock_authorization.sql`, `mock-gateway/src/main/java/com/mockpg/MockClock.java`, `mock-gateway/src/main/java/com/mockpg/StoreHooks.java`(테스트 동기화 지점, 운영에서는 아무것도 하지 않는 기본 구현)
- Test: `mock-gateway/src/test/java/com/mockpg/AuthorizationControllerTest.java`(기존 수정), `mock-gateway/src/test/java/com/mockpg/MockDatabaseTest.java`(Testcontainers MySQL 공용 기반)

**Interfaces:**
- Produces (HTTP):
  - `POST /v1/authorizations` 본문 `{"requestId","amount","authToken","requestedAt"}`(requestedAt: ISO-8601 UTC, 필수). 기한 안: 기존처럼 200 `{"requestId","status","extTxId","declineCode"}`. 기한 밖 또는 `NOT_PROCESSED` 행이 이미 있음: **410** `{"code":"AUTHORIZATION_WINDOW_EXPIRED"}`. 같은 requestId에 다른 금액: 기존 409.
  - `PUT /admin/clock` 본문 `{"instant":"..."}` → 204, `DELETE /admin/clock` → 시스템 시계로 복귀. `mockpg.admin.clock-control-enabled=false`(기본)면 두 엔드포인트는 404.
  - `GET /admin/stats` → `{"authorizeCalls","approvedCount","inquireCalls"}`. `POST /admin/reset`은 테이블 비우기와 카운터 초기화.
- Produces (DB): `mock_authorization(request_id VARCHAR(64) PK utf8mb4_0900_bin, status VARCHAR(16) NOT NULL, amount BIGINT NULL, ext_tx_id VARCHAR(64) NULL, decline_code VARCHAR(64) NULL, requested_at DATETIME(6) NOT NULL, created_at DATETIME(6) NOT NULL)`. status ∈ `APPROVED`, `DECLINED`, `NOT_PROCESSED`.
- Produces (설정): `mockpg.authorization-window`(기본 `5m`), `mockpg.admin.clock-control-enabled`(기본 false), `spring.datasource.*`(환경 변수 `MOCKPG_DB_URL`, `MOCKPG_DB_USERNAME`, `MOCKPG_DB_PASSWORD`).
- Produces (Java): `AuthorizationStore.authorize(String requestId, long amount, String authToken, Instant requestedAt) : Decision` — `Decision`은 sealed: `Recorded(Result)`, `Expired`. `boolean isExpired(Instant requestedAt, Instant now)` = `Duration.between(requestedAt, now).compareTo(window) > 0`.
- Produces (앱):
  - `record AuthorizationRequest(String provider, String merchantRequestId, Money amount, String authToken, Instant requestedAt)` — toString 마스킹 유지. 어댑터는 `requestedAt`을 ISO-8601 UTC 문자열로 보낸다
  - `IntegrationTest`: MySQL과 Mock 컨테이너가 하나의 Testcontainers `Network`를 쓰고 MySQL 별칭은 `mysql`. Mock 환경 변수: `MOCKPG_DB_URL=jdbc:mysql://mysql:3306/mockpg?createDatabaseIfNotExist=true`, `MOCKPG_DB_USERNAME=root`, `MOCKPG_DB_PASSWORD=<MySQL 컨테이너 비밀번호>`, `MOCKPG_ADMIN_CLOCK_CONTROL_ENABLED=true`, **`MOCKPG_AUTHORIZATION_WINDOW=3650d`**(임시: Phase 1 테스트가 앱 시계를 과거로 고정하므로, Task 3에서 시계를 동기화한 뒤 `5m`으로 바꾼다)
  - `MockGatewayClient.Stats(long authorizeCalls, long approvedCount, long inquireCalls)`

- [ ] **Step 1: 실패하는 테스트 작성** (`MockDatabaseTest`를 상속, 각 테스트 전 `/admin/reset`)

```java
@Test void approvalIsPersistedAndSurvivesNewStoreInstance()   // 승인 후 새 AuthorizationStore로 같은 requestId → 같은 extTxId, authorizeCalls 기록
@Test void sameRequestIdSameAmountReturnsStoredResult()        // 기존 멱등 동작 유지
@Test void sameRequestIdDifferentAmountIs409()                 // 기존 유지
@Test void expiredRequestIsRejectedWith410AndRecordsNotProcessed() // 시계를 requestedAt+5m+1μs로 → 410, 행 status=NOT_PROCESSED, amount 기록
@Test void exactlyAtWindowIsAccepted()                         // 시계 = requestedAt+5m → 200 APPROVED
@Test void notProcessedRowBlocksLaterAuthorization()           // NOT_PROCESSED 행 존재 후 기한 안 requestedAt으로 와도 410
@Test void clockControlIsDisabledByDefault()                   // 별도 컨텍스트(property false) → PUT /admin/clock 404
@Test void authTokenIsMaskedInToString()                       // 기존 유지
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :mock-gateway:test` → 컴파일 실패 또는 위 테스트 실패

- [ ] **Step 3: 구현** — `AuthorizationStore`는 JdbcTemplate으로 `INSERT`를 시도하고, 기본키 중복이면 기존 행을 다시 읽어 그 행으로 응답한다(설계 §5.1 "판정은 requestId 행 하나로"). 기한 밖이면 `NOT_PROCESSED` 행을 같은 방식으로 넣는다. 시각은 `MockClock`(기본 시스템 UTC, admin으로 고정 가능)에서 읽는다.
  - **트랜잭션 경계**: INSERT와 재조회는 각각 별도 문장으로, Spring 트랜잭션 없이 autocommit으로 실행한다. 먼저 들어간 INSERT가 커밋되기 전에 두 번째 INSERT가 오면 InnoDB는 두 번째를 기다리게 했다가 첫 번째 커밋 뒤 중복 키 오류를 낸다. 그 뒤의 재조회는 새 문장이므로 커밋된 행을 읽는다.
  - **테스트 동기화 지점**: `StoreHooks`에 `beforeInsert(String requestId, String status)`를 두고 `AuthorizationStore`가 판정을 마친 뒤 INSERT 직전에 호출한다. 기본 빈은 아무것도 하지 않는다. Mock 테스트는 이 빈을 바꿔 끼워 요청을 멈추고 재개한다(Task 2).
  - **compose**: `mysql`에 healthcheck(`mysqladmin ping -h localhost -uroot -proot`, interval 5s, retries 20)를 넣는다. `mock-gateway-a`에 `mockpg` 연결(`jdbc:mysql://mysql:3306/mockpg?createDatabaseIfNotExist=true`, root 계정)과 `depends_on: mysql: condition: service_healthy`를 넣는다. 단순 `depends_on`은 MySQL이 접속을 받을 준비가 됐는지까지 보장하지 않는다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :mock-gateway:test` → 전부 PASS. 이어서 `./gradlew test` → 앱 Phase 1 테스트 전체 PASS(앱 동작은 승인 요청에 requestedAt을 싣는 것만 바뀐다)

- [ ] **Step 5: 커밋** — `git commit -m "Mock 승인 기록 영속화와 요청 시각 기반 유효 기한, 시계 조정 API"`

---

### Task 2: Mock 조회 API

**Files:**
- Create: `mock-gateway/src/main/java/com/mockpg/InquiryController.java`
- Modify: `mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java`
- Test: `mock-gateway/src/test/java/com/mockpg/InquiryControllerTest.java`

**Interfaces:**
- Consumes: Task 1 `mock_authorization`, `MockClock`, `isExpired`
- Produces (HTTP): `GET /v1/authorizations/{requestId}?requestedAt=<ISO-8601>` → 200 `{"requestId","status","extTxId","declineCode","amount"}`
  - 행 APPROVED → `status=APPROVED`, extTxId, amount / 행 DECLINED → `DECLINED`, declineCode, amount / 행 NOT_PROCESSED → `NOT_FOUND_FINAL`(나머지 null)
  - 행 없음·기한 안 → `NOT_FOUND`(아무것도 쓰지 않음) / 행 없음·기한 밖 → `NOT_PROCESSED` 행(amount null)을 넣고 `NOT_FOUND_FINAL`
  - 조회마다 `inquireCalls` 증가. `requestedAt` 누락·형식 오류 → 400
- Produces (Java): `AuthorizationStore.inquire(String requestId, Instant requestedAt) : InquiryView`

- [ ] **Step 1: 실패하는 테스트 작성**

```java
@Test void approvedInquiryReturnsExtTxIdAndAmount()
@Test void declinedInquiryReturnsDeclineCodeAndAmount()
@Test void missingWithinWindowIsNotFoundAndWritesNothing()      // 행 수 0 유지
@Test void missingAfterWindowIsNotFoundFinalAndBlocksAuthorize() // 이후 같은 requestId 승인 → 410
@Test void windowBoundaryIsInclusive()                          // 서로 다른 requestId: 정확히 기한 → NOT_FOUND, +1μs → NOT_FOUND_FINAL
// 경합 테스트: StoreHooks로 두 요청을 INSERT 직전에 멈추고 재개 순서를 정해 먼저 커밋하는 쪽을 고정한다.
//   1) 시계 = 기한 시각. 승인 요청이 기한 안 판정을 마치고 beforeInsert(APPROVED)에서 멈춘다
//   2) 시계 = 기한 + 1μs. 같은 requestId·requestedAt 조회가 행 없음·기한 밖 판정 후 beforeInsert(NOT_PROCESSED)에서 멈춘다
//   3) 아래 순서로 재개한다. 매 경우 새 requestId, 모든 대기는 5초 제한
@Test void approvalRowWinsRace()
    // 승인 먼저 재개·커밋 → 조회 재개(중복 키 → 재조회)
    // 승인 200 APPROVED, 조회 APPROVED(같은 extTxId·금액), mock_authorization 행 1건 status=APPROVED
@Test void notProcessedRowWinsRace()
    // 조회 먼저 재개·커밋 → 승인 재개(중복 키 → 재조회)
    // 승인 410, 조회 NOT_FOUND_FINAL, 행 1건 status=NOT_PROCESSED
@Test void inquireCallsAreCounted()
@Test void missingRequestedAtIs400()
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :mock-gateway:test --tests '*InquiryControllerTest'` → 실패

- [ ] **Step 3: 구현** — Task 1의 "INSERT 시도 → 중복이면 재조회" 경로와 `StoreHooks.beforeInsert`를 그대로 쓴다. 조회와 승인이 같은 행을 두고 경합하면 먼저 커밋된 행이 둘의 답이 된다.

- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 이어서 `./gradlew :mock-gateway:test` 전체 PASS

- [ ] **Step 5: 커밋** — `git commit -m "Mock 조회 API: 승인 기록·확정 미처리 조회와 기한 경계 원자 판정"`

---

### Task 3: 테스트 시계 — 조정 가능 시계와 Mock 시계 동기화

**Files:**
- Create: `src/test/java/com/paymentlab/support/{MutableClock,TestTime}.java`
- Modify: `src/test/java/com/paymentlab/support/{IntegrationTest,MockGatewayClient}.java`, `src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java`(Clock spy 제거)
- Test: 기존 앱 테스트 전체 + `src/test/java/com/paymentlab/support/TestTimeTest.java`

이 Task 뒤로는 모든 앱 통합 테스트가 앱 시계와 Mock 시계를 같은 시각으로 맞춘 상태에서 돈다. 그래서 Task 1의 임시 유효 기한(`3650d`)을 설계값 `5m`으로 되돌린다. 앱 운영 코드는 바꾸지 않는다.

**Interfaces:**
- Consumes: Task 1 admin API(`PUT/DELETE /admin/clock`)
- Produces:
  - `MutableClock extends Clock` — `set(Instant)`, `advance(Duration)`, UTC
  - `TestTime` 빈 — `now() : Instant`, `set(Instant)`, `advance(Duration)`: 앱 `MutableClock`과 Mock `PUT /admin/clock`을 함께 옮긴다. `IntegrationTest`의 `@BeforeEach`가 `TestTime.set(Instant.parse("2026-12-16T01:00:00Z"))`로 초기화한다
  - `MockGatewayClient.setClock(Instant)`, `resetClock()`
  - `MutableClock`은 `@TestConfiguration`의 `@Primary Clock` 빈으로 `IntegrationTest`에 등록한다
  - `IntegrationTest`의 `MOCKPG_AUTHORIZATION_WINDOW`를 `5m`으로 바꾼다

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// TestTimeTest extends IntegrationTest
@Test void setMovesAppAndMockClocksTogether()   // set(t) 후 앱 clock.instant()==t, Mock으로 기한 판정이 t 기준
@Test void advanceMovesBoth()
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*TestTimeTest'` → 컴파일 실패

- [ ] **Step 3: 구현** — `PaymentServiceIntegrationTest`의 `@MockitoSpyBean Clock`과 순차 stub(`fixClock`)을 `TestTime.set`으로 바꾼다. TX1·TX2 시각을 다르게 둬야 하는 테스트는 gateway spy 안에서 `testTime.advance(...)`로 옮긴다. 단언은 바꾸지 않는다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew test` → 앱·Mock 전체 PASS(Phase 1 테스트 포함)

- [ ] **Step 5: 커밋** — `git commit -m "테스트 시계: 앱·Mock 시계 동기화와 설계 유효 기한 적용"`

---

### Task 4: V3 스키마와 도메인 — recovery_task, 계약 버전, NOT_SENT, 실패 근거

**Files:**
- Create: `src/main/resources/db/migration/V3__recovery.sql`, `src/main/java/com/paymentlab/payment/domain/{GatewayContract,FailureEvidence}.java`, `src/main/java/com/paymentlab/recovery/domain/{RecoveryTask,RecoveryTaskState,RecoveryOutcome}.java`, `src/main/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepository.java`
- Modify: `src/main/java/com/paymentlab/payment/domain/{AttemptStatus,PaymentAttempt,PaymentLeg,Payment}.java`, Phase 1 호출부(`PaymentCompletion`의 `markFailed`/`fail` 호출), `src/test/java/com/paymentlab/support/IntegrationTest.java`(`TABLES_IN_DELETE_ORDER` 맨 앞에 `recovery_task`)
- Test: `src/test/java/com/paymentlab/payment/domain/{PaymentAttemptTest,PaymentLegTest,PaymentTest}.java`, `src/test/java/com/paymentlab/recovery/domain/RecoveryTaskTest.java`, `src/test/java/com/paymentlab/recovery/infrastructure/V3MigrationTest.java`

**Interfaces:**
- Produces (V3):
  - `payment_attempt.gateway_contract VARCHAR(16) NOT NULL DEFAULT 'LEGACY'`
  - `recovery_task(id BIGINT PK AI, attempt_id BIGINT NOT NULL FK→payment_attempt, task_type VARCHAR(32) NOT NULL, state VARCHAR(16) NOT NULL, retry_count INT NOT NULL, next_run_at DATETIME(6) NOT NULL, lease_owner VARCHAR(64) NULL, lease_until DATETIME(6) NULL, last_outcome VARCHAR(32) NULL, alerted_at DATETIME(6) NULL, version BIGINT NOT NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL)`, `uk_recovery_task_attempt_type UNIQUE(attempt_id, task_type)`, `idx_recovery_task_state_next_run (state, next_run_at)`
  - 보정: status가 SENDING/UNKNOWN인 기존 Attempt마다 `INQUIRE_AUTHORIZATION`, `PENDING`, `retry_count=0`, `next_run_at = COALESCE(next_check_at, lease_until, created_at)`, `version=0` 행 삽입
- Produces (도메인):
  - `enum AttemptStatus { SENDING, UNKNOWN, SUCCEEDED, REJECTED, NOT_SENT }`
  - `enum GatewayContract { LEGACY, WINDOWED }`, `enum FailureEvidence { GATEWAY_DECLINED, CONFIRMED_NOT_PROCESSED }`
  - `PaymentAttempt.authorizeSending(...)`는 `gatewayContract = WINDOWED`, `createdAt = now.truncatedTo(MICROS)`로 만든다. `gatewayContract() : GatewayContract`
  - `PaymentAttempt.markNotSent(Instant now)` — `gatewayContract == WINDOWED`이고 SENDING/UNKNOWN일 때만. LEGACY면 상태와 일정을 바꾸기 전에 `IllegalStateException`(작업자는 LEGACY의 NOT_FOUND_FINAL을 이 메서드로 보내지 않고 UNKNOWN 재예약으로 처리한다. 도메인은 이중 방어다)
  - `PaymentAttempt.rescheduleCheck(Instant now, Instant nextCheckAt)` — UNKNOWN에서만
  - `Payment.markFailed(FailureEvidence evidence, Instant now)`, `PaymentLeg.fail(FailureEvidence evidence)` — 근거 null이면 `IllegalArgumentException`. 근거 없는 기존 시그니처는 제거
  - `Payment.markUnknown(Instant now)`, `PaymentLeg.markUnknown()` — UNKNOWN에서 호출하면 상태 유지(멱등)
  - `enum RecoveryTaskState { PENDING, DONE }`, `enum RecoveryOutcome { NOT_FOUND, PENDING, INQUIRY_FAILED, AMOUNT_MISMATCH, LEGACY_NOT_FOUND_FINAL }`
  - `RecoveryTask.inquireAuthorization(long attemptId, Instant nextRunAt, Instant now)`; `claim(String owner, Instant leaseUntil, Instant now)`, `complete(Instant now)`, `reschedule(RecoveryOutcome outcome, Instant nextRunAt, Instant now)`(retryCount+1, lease 비움), `scheduleAfterUnknown(Instant nextRunAt, Instant now)`(TX2 Unknown용, PENDING일 때 무조건 설정, retryCount 유지 — Task 4 리뷰에서 `pullForward`에서 개명), `markAlerted(Instant now) : boolean`(최초 기록이면 true, DONE 거부); `version`은 JPA `@Version`
  - `RecoveryTaskRepository`: `findByAttemptIdAndTaskType`, `findForUpdateById(long)`, `claimNextDue(Instant now) : Optional<RecoveryTask>`(native: `state='PENDING' AND next_run_at <= :now AND (lease_until IS NULL OR lease_until < :now) ORDER BY next_run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED`)

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// PaymentAttemptTest
@Test void newAttemptIsWindowedAndMicrosTruncated()   // now에 나노초 123456789 → createdAt 나노초 123456000
@Test void notSentOnlyFromSendingOrUnknown()
@Test void legacyAttemptCannotBeMarkedNotSent()       // LEGACY SENDING·UNKNOWN 각각 직접 호출 → 예외, 상태·leaseUntil·nextCheckAt 불변
@Test void rescheduleOnlyFromUnknown()
// PaymentTest / PaymentLegTest
@Test void markFailedRequiresEvidence()              // null → IllegalArgumentException
@Test void markUnknownIsIdempotentFromUnknown()
// RecoveryTaskTest
@Test void rescheduleIncrementsRetryAndClearsLease()
@Test void scheduleAfterUnknownSetsEarlierOrLaterAndKeepsRetryCount()
// V3MigrationTest — 같은 MySQL 컨테이너에 새 데이터베이스를 만들어 Flyway target=2까지 적용,
//   SENDING·UNKNOWN·SUCCEEDED Attempt 삽입 후 V3 적용
@Test void v3BackfillsTasksForUnresolvedLegacyAttempts() // SENDING·UNKNOWN만 작업 행, gateway_contract='LEGACY'
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests 'com.paymentlab.payment.domain.*' --tests 'com.paymentlab.recovery.*'` → 컴파일 실패

- [ ] **Step 3: 구현** — V3와 엔티티 매핑(`ddl-auto: validate` 통과). `PaymentCompletion`의 Declined 분기는 `GATEWAY_DECLINED`를 넘긴다.

- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 이어서 `./gradlew test` 전체 PASS

- [ ] **Step 5: 커밋** — `git commit -m "V3 복구 작업 스키마와 계약 버전, NOT_SENT·실패 근거 도메인"`

---

### Task 5: TX1·TX2와 복구 작업 연결, 결과 반영 공용화

**Files:**
- Create: `src/main/java/com/paymentlab/payment/application/{AttemptResultApplier,RecoveryScheduling}.java`, `src/main/java/com/paymentlab/recovery/application/RecoveryTaskService.java`
- Modify: `src/main/java/com/paymentlab/payment/application/{PaymentPreparation,PaymentCompletion}.java`
- Test: `src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java`(추가)

**Interfaces:**
- Consumes: Task 4 도메인과 `RecoveryTask`
- Produces:
  - `interface RecoveryScheduling`(payment.application, 구현은 recovery.application의 `RecoveryTaskService`. payment가 recovery를 직접 의존하지 않게 한다): `scheduleAuthorizationInquiry(long attemptId, Instant nextRunAt, Instant now)`, `completeAuthorizationInquiry(long attemptId, Instant now)`, `scheduleAuthorizationInquiryAfterUnknown(long attemptId, Instant nextRunAt, Instant now)`. 마지막 두 개는 작업 행을 `findForUpdateById`로 잠근 뒤 바꾼다(락 순서의 마지막)
  - `AttemptResultApplier`(payment.application, 트랜잭션 없는 컴포넌트, 호출자가 Payment → Leg → Attempt를 잠근 상태에서 부른다):
    - `approve(Payment, PaymentLeg, PaymentAttempt, String extTxId, Instant now)` — markSucceeded, `saveAndFlush(PaymentEntry.authorized)`, approve, markPaid
    - `decline(Payment, PaymentLeg, PaymentAttempt, Instant now)` — markRejected, fail(GATEWAY_DECLINED), markFailed(GATEWAY_DECLINED)
    - `notSent(Payment, PaymentLeg, PaymentAttempt, Instant now)` — markNotSent, fail(CONFIRMED_NOT_PROCESSED), markFailed(CONFIRMED_NOT_PROCESSED)
    - `unresolved(Payment, PaymentLeg, PaymentAttempt, Instant nextCheckAt, Instant now)` — SENDING이면 markUnknown, UNKNOWN이면 rescheduleCheck; Leg·Payment markUnknown
  - TX1: Attempt 저장 직후 `scheduleAuthorizationInquiry(attemptId, attempt.leaseUntil(), now)`. `requestedAt = attempt.createdAt()`은 Task 1에서 이미 연결됐고, Task 4의 마이크로초 절삭으로 DB 값과 같아진다(아래 `requestedAtEqualsStoredCreatedAt`이 고정)
  - TX2: Approved/Declined → applier 후 `completeAuthorizationInquiry`; Unknown → `unresolved(..., now + 5s)` 후 `scheduleAuthorizationInquiryAfterUnknown(attemptId, now + 5s, now)`(Attempt `next_check_at`과 작업 `next_run_at`이 같은 값). 5s와 TX1의 10s(lease 만료)는 jitter 없는 정확한 값이다(Global Constraints 표)

- [ ] **Step 1: 실패하는 테스트 작성**

```java
@Test void prepareCreatesPendingInquiryTaskAtLeaseExpiry()   // TX1 후 작업 1행, PENDING, next_run_at = created_at + 10s, retry 0
@Test void approvedCompletionMarksTaskDone()
@Test void declinedCompletionMarksTaskDone()
@Test void unknownCompletionPullsTaskForwardFiveSeconds()     // next_run_at = TX2 시각 + 5s, attempt.next_check_at 동일
@Test void requestedAtEqualsStoredCreatedAt()                 // 나노초가 있는 시각으로 TX1 → Mock 저장 requested_at == DB payment_attempt.created_at
@Test void completionRollbackKeepsTaskPending()               // 기존 failedEntryInsertRollsBackCompletion에 작업 PENDING 단언 추가
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*PaymentServiceIntegrationTest'` → 실패

- [ ] **Step 3: 구현** — `PaymentCompletion`의 분기 본문을 `AttemptResultApplier` 호출로 바꾼다. 기존 소속·활성 시도 검사와 로그 정책은 유지한다.

- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, `./gradlew test` 전체 PASS

- [ ] **Step 5: 커밋** — `git commit -m "TX1·TX2에 복구 작업 생성·완료·재예약 연결과 결과 반영 공용화"`

---

#### Task 5 착수 조건과 결정 사항 (Task 4 Codex 리뷰 `docs/superpowers/reviews/2026-12-18-phase2a-task4-review.md`)

- **중간 버전 누락 점검 (M-1)**: V3는 적용 시점의 미확정 거래만 보정한다. Task 4 버전으로 결제를 받았다면 TX1이 작업을 만들지 않은 SENDING·UNKNOWN이 남을 수 있다. Task 4와 Task 5는 같은 배포 단위로 다루고, TX1의 작업 생성이 연결되기 전에는 결제 유입을 재개하지 않는다(README 배포 절차). 착수 시 아래 읽기 전용 SQL로 누락을 확인하고, 누락이 있으면 계약 버전을 보존한 채 누락된 `INQUIRE_AUTHORIZATION` 작업만 만드는 후속 마이그레이션(V4)을 검토한다. 적용 뒤 누락 0건, 기존 작업의 중복·변경 없음을 검증한다.

  ```sql
  SELECT a.id, a.status, a.gateway_contract
  FROM payment_attempt a
  LEFT JOIN recovery_task t
    ON t.attempt_id = a.id AND t.task_type = 'INQUIRE_AUTHORIZATION'
  WHERE a.status IN ('SENDING', 'UNKNOWN') AND t.id IS NULL;
  ```

- **늦은 TX2 Unknown과 이미 선점된 작업의 lease 정책 (Task 5에서 확정)**: 예) 10초에 작업자 A가 40초까지 선점하고, 11초에 TX2 Unknown이 16초로 재예약한다. 작업 version이 바뀌므로 A의 결과는 폐기된다. 남은 문제는 A의 lease를 둘지 여부다.

  | 정책 | 영향 |
  |---|---|
  | 기존 lease 유지 | 중복 조회를 억제하지만, 예약 시각(16초)이 지나도 40초가 지나야 다시 선점된다 |
  | **lease 해제 (Task 5에서 확정)** | 예약 시각부터 다시 조회할 수 있다. A의 조회와 겹칠 수 있지만 조회는 새 승인을 만들지 않고(Mock은 같은 requestId의 먼저 저장된 판정을 재사용), A의 늦은 결과는 version 검사로 폐기된다 |

  **확정: lease 해제**(Task 5, 커밋 `d98e317`). `RecoveryTask.scheduleAfterUnknown`이 lease를 비우고 version을 올리며, `RecoveryTaskTest`가 해제를 고정한다. 설계 §5.3·§5.4와 목표 절도 이 결정에 맞게 갱신했다(Task 5 Codex 리뷰 M-3). `next_check_at = now + 5s`가 "그 시각부터 선점 가능"을 뜻하게 되어 설계 §5.3의 불변식과 맞는다. Task 5에서 `scheduleAuthorizationInquiryAfterUnknown`의 lease 처리를 확정하고(해제하면 `RecoveryTask`에 해당 메서드나 인자를 추가), Task 7에서 재선점 가능 시각과 이전 작업자의 늦은 결과 폐기를 검증한다.
- **근거와 Attempt 상태의 일치 (L 연계)**: `FailureEvidence` 인자 검사는 null 여부만 본다. 공용 결과 반영(`AttemptResultApplier`)에서 `GATEWAY_DECLINED`는 Attempt `REJECTED`와, `CONFIRMED_NOT_PROCESSED`는 `WINDOWED` Attempt의 `NOT_SENT`와만 함께 쓰이도록 고정하고 테스트한다(`notSent`가 LEGACY Attempt에 호출되면 도메인이 거부한다는 것도 단언).

### Task 6: 결제사 조회 포트와 HTTP 어댑터, 응답 크기 상한

**Files:**
- Create: `src/main/java/com/paymentlab/gateway/port/{InquiryRequest,InquiryResult}.java`
- Modify: `src/main/java/com/paymentlab/gateway/port/PaymentGateway.java`, `src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java`, `docs/spec/decisions.md`(사유 표)
- Test: `src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java`

**Interfaces:**
- Produces:
  - `record InquiryRequest(String provider, String merchantRequestId, Instant requestedAt)`
  - `sealed interface InquiryResult`: `Approved(String extTxId, Money amount)`, `Declined(String declineCode, Money amount)`, `NotFound()`, `NotFoundFinal()`, `Pending()`, `Failed(String reason)`
  - `PaymentGateway.inquire(InquiryRequest request) : InquiryResult` — `GET {base-url}/v1/authorizations/{merchantRequestId}?requestedAt=<ISO-8601 UTC>`
  - 검증(승인 응답과 같은 엄격 파서·사유 코드 재사용): HTTP 200, Content-Type, UTF-8, 중복 키·후행 토큰, 문자열 필드 타입, requestId 일치, status ∈ {APPROVED, DECLINED, NOT_FOUND, NOT_FOUND_FINAL, PENDING}. APPROVED: extTxId 1~64자, amount 양의 JSON 정수, declineCode null. DECLINED: declineCode 공백 아님, amount 양의 JSON 정수, extTxId null. NOT_FOUND·NOT_FOUND_FINAL·PENDING: extTxId·declineCode·amount 모두 null. 위반은 `Failed(<사유>)`. 새 사유 `INVALID_AMOUNT`, `RESPONSE_TOO_LARGE`
  - 응답 크기 상한 `MAX_RESPONSE_BYTES = 16 * 1024`: 승인과 조회 모두. 초과 시 승인 `Unknown("RESPONSE_TOO_LARGE")`, 조회 `Failed("RESPONSE_TOO_LARGE")`. 읽기는 상한 + 1바이트까지만 한다
  - 예외 처리 범위는 승인과 같다: `RestClientException` 계열 → `Failed("COMMUNICATION_ERROR")`, 그 외 RuntimeException 전파

- [ ] **Step 1: 실패하는 테스트 작성** (MockRestServiceServer, 원시 바이트 응답은 Phase 1 방식)

```java
@Test void inquiryApprovedWithAmount()
@Test void inquiryDeclinedWithAmount()
@Test void inquiryNotFoundNotFoundFinalPending()
@Test void inquiryMissingOrNonIntegerAmountIsFailed()      // 누락, "80000", 80000.5, true, 0, -1 → Failed("INVALID_AMOUNT") 또는 INVALID_FIELD_TYPE
@Test void inquiryConflictingFieldsIsFailed()              // NOT_FOUND인데 amount 있음, APPROVED인데 declineCode 있음
@Test void inquiryRequestIdMismatchIsFailed()
@Test void inquiryHttpErrorsAndMalformedAreFailed()        // 500, 404, 잘못된 JSON, 잘못된 UTF-8
@Test void inquirySendsRequestedAtAsIsoUtc()               // 쿼리 파라미터 값 단언
@Test void oversizedResponseIsUnknownOrFailed()            // 16KiB + 1 → 승인 Unknown, 조회 Failed, 사유 RESPONSE_TOO_LARGE
@Test void bodyStallAfterHeadersIsTimedOut()               // 실제 소켓 서버: 헤더 전송 후 본문 정지 → read timeout 안에 Unknown("COMMUNICATION_ERROR")
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*HttpPaymentGatewayTest'` → 실패

- [ ] **Step 3: 구현** — 승인 경로의 검증 로직을 승인·조회가 함께 쓰도록 나누되 기존 승인 테스트의 사유 단언은 그대로 통과해야 한다. `decisions.md` "Task 4 리뷰 반영" 사유 표에 새 사유 두 개를 추가한다.

- [ ] **Step 4: 통과 확인** — 같은 명령 PASS

- [ ] **Step 5: 커밋** — `git commit -m "결제사 조회 포트와 어댑터, 응답 크기 상한과 본문 정지 timeout 고정"`

---

### Task 7: 복구 작업자

**Files:**
- Create: `src/main/java/com/paymentlab/recovery/application/{RecoveryClaimer,ClaimedTask,RecoveryAlert,RecoveryApplier,RecoveryBackoff,RecoveryJitter,RecoveryProperties,RecoveryWorker}.java`, `src/main/java/com/paymentlab/recovery/worker/{RecoveryScheduler,RecoverySchedulingConfig}.java`
- Modify: `src/main/resources/application.yml`(`payment.recovery.*`), `src/test/java/com/paymentlab/support/IntegrationTest.java`(`payment.recovery.enabled=false`를 테스트 속성으로)
- Test: `src/test/java/com/paymentlab/recovery/application/{RecoveryBackoffTest,RecoveryWorkerTest,RecoveryLockingTest}.java`, `src/test/java/com/paymentlab/recovery/worker/RecoverySchedulerTest.java`

**Interfaces:**
- Consumes: Task 4 `RecoveryTask`·`RecoveryTaskRepository.claimNextDue`, Task 5 `AttemptResultApplier`, Task 6 `PaymentGateway.inquire`
- Produces:
  - `RecoveryProperties`(`payment.recovery.*`, `@ConfigurationProperties` record, `RecoverySchedulingConfig`의 `@EnableConfigurationProperties`로 등록): `enabled`(기본 true, 통합 테스트 false), `poll-interval`(기본 1s), `max-tasks-per-run`(기본 10), `task-lease`(기본 30s), `alert-after`(30m)
  - `RecoverySchedulingConfig` — `@EnableScheduling`을 여기에만 둔다(현재 앱에 없음). `@ConditionalOnProperty(name = "payment.recovery.enabled", havingValue = "true", matchIfMissing = true)`로 `RecoveryScheduler` 빈과 스케줄링을 함께 켠다. `RecoveryWorker`와 `RecoveryProperties`는 enabled와 무관하게 등록된다(테스트가 `runOnce`를 직접 부른다)
  - `RecoveryBackoff.nextDelay(int retryCountAfterIncrement) : Duration` — `retryCount`가 1이면 15s, 2면 60s, 3 이상이면 300s에 `RecoveryJitter.factor()`(기본 0.8~1.2 균등, 테스트 빈은 1.0)를 곱한다. 최초 예약 5s·10s는 이 메서드를 쓰지 않는다(Global Constraints 표)
  - `RecoveryClaimer.claimNext(String owner) : Optional<ClaimedTask>` — `@Transactional(READ_COMMITTED)`:
    1. `claimNextDue(now)`로 작업 행만 잠근다
    2. Attempt·Leg·Payment는 **잠금 없는** 조회로 읽는다(조회 요청 구성과 알림 판단용)
    3. `claim(owner, now + task-lease, now)`. `claim`은 `nextRunAt <= now`, 기존 lease `< now`, 새 lease `> now`, owner 1~64자를 검사하므로(Task 4 리뷰 M-2·M-3), `claimNextDue`에 넘긴 것과 **같은 `now`**를 넘긴다. Attempt `created_at + alert-after <= now`이면 `markAlerted(now)`를 부르고, 반환값이 true(최초 기록)일 때만 알림 대상으로 표시한다(30분 경과 판단은 선점 서비스에 둔다)
    4. 모든 변경 뒤 `entityManager.flush()`를 호출하고, **그 다음에** 엔티티의 `version()`을 읽어 반환 객체를 만든다. JPA `@Version`은 flush 때 증가하므로 flush 전에 읽으면 커밋된 행보다 1 작은 값이 담겨 자기 반영까지 거부된다. 버전을 수동으로 올리지 않는다
  - 반환 `record ClaimedTask(long taskId, long attemptId, long version, String owner, InquiryRequest request, Optional<RecoveryAlert> alert)`, `record RecoveryAlert(long paymentId, long attemptId, int retryCount, Duration elapsed, RecoveryOutcome lastOutcome /* null 가능: 첫 조회 전 */)`. `alert`가 있으면 `RecoveryWorker`가 **선점 커밋 뒤** 별도 재조회 없이 WARN을 남긴다
  - Task 5 리뷰 연계: `RecoveryTaskService`의 `completeAuthorizationInquiry`·`scheduleAuthorizationInquiryAfterUnknown`은 version·lease_owner를 검사하지 않는 TX2 전용 경로다. 작업자는 이 둘을 재사용하지 않고, 잠근 `RecoveryTask`의 version·owner를 직접 확인한 뒤 `RecoveryTask` 메서드를 호출한다. `AttemptResultApplier`는 `MANDATORY`이고 소속·활성 Attempt를 검증하므로 작업자 반영 트랜잭션 안에서 호출한다(상태·version·owner 검사는 작업자 책임). applier가 던진 예외는 `MANDATORY` 프록시를 지나며 호출자 트랜잭션을 rollback-only로 표시한다. 작업자가 그 예외를 잡고 커밋하면 `UnexpectedRollbackException`이 나므로, 작업자는 version·owner·소속·활성 검사를 **applier 호출 전에 직접** 끝내고 불일치면 아무것도 쓰지 않고 반환한다. applier 예외는 반영 트랜잭션 전체 롤백으로 다룬다.
  - `RecoveryApplier.apply(ClaimedTask claimed, InquiryResult result) : void` — `@Transactional(READ_COMMITTED)`: Payment → Leg → Attempt → task 잠금. task가 PENDING이고 `version == claimed.version()`이며 `leaseOwner == claimed.owner()`, Attempt가 SENDING/UNKNOWN, 소속·활성 시도 검사 통과, `task.attemptId == attempt.id`, 조회 요청의 provider·merchantRequestId·requestedAt이 Attempt와 일치(Task 7 Codex 리뷰 M-2)일 때만 설계 §5.4 결과 표대로 반영한다. 아니면 아무것도 쓰지 않고 반환한다. `AMOUNT_MISMATCH`로 바뀔 때마다(재진입마다, 연속 불일치는 1회) 커밋 후 WARN(paymentId, attemptId만. Task 7 Codex 리뷰 M-3 정책 B)
  - `RecoveryWorker.runOnce(String owner) : int` — 처리 건수 반환. 한 건씩 claim → `gateway.inquire`(TX 밖) → apply를 `max-tasks-per-run`까지 반복. `@Transactional(propagation = NEVER)`로 상위 트랜잭션 합류를 거부한다(Task 7 Codex 리뷰 M-1)
  - 기동 검사(Task 7 Codex 리뷰 L-2): 결제사별 connect + read timeout 최댓값 ≥ `task-lease`이면 기동 시 WARN 1회(실패 아님)
  - 계획 결함 기록(Task 7 리뷰): 아래 stale 계열 테스트는 모두 작업이 DONE이거나 Attempt가 확정된 뒤의 반영이라 version·owner 가드를 단독으로 검증하지 못했다. 작업이 아직 열린 상태의 테스트 3건(`staleClaimIsDiscardedWhileTaskIsStillOpenAfterReclaimByOtherOwner`, `staleClaimIsDiscardedWhenSameOwnerReclaims`, `lateUnknownAloneInvalidatesOpenClaim`)을 구현 중 추가했다
  - `RecoveryScheduler` — `@Scheduled(fixedDelayString = "${payment.recovery.poll-interval}")`, `enabled=false`면 빈 등록 안 함. owner = **UUID 문자열(36자)** — `lease_owner`는 64자 상한이라 `hostname:pid:UUID`는 넘칠 수 있다(Task 4 리뷰 M-2). 호스트명·PID가 필요하면 로그의 진단 정보로만 남긴다

- [ ] **Step 1: 실패하는 테스트 작성** (`RecoveryWorkerTest extends IntegrationTest`. 상황은 결제 API·TX1 또는 테이블 직접 삽입과 `@MockitoSpyBean PaymentGateway`로 만든다. 시간은 `TestTime`)

```java
// RecoveryBackoffTest
@Test void delaysFollowFiveFifteenSixtyThreeHundredSecondsCapped()   // retry 0..5 → 5s,15s,60s,300s,300s,300s (jitter 1.0)
@Test void jitterStaysWithinTwentyPercent()

// RecoveryWorkerTest
@Test void sendingAfterLeaseIsResolvedToPaid()          // Mock에 승인 있음 → PAID, Leg APPROVED, entry 1, 작업 DONE, authorizeCalls 1, inquireCalls 1
@Test void declinedInquiryFailsWithEvidence()
@Test void windowedNotFoundFinalBecomesNotSentAndFailed() // 같은 주문 새 결제 → 201
@Test void notFoundWithinWindowStaysUnknown()           // retry 1, next_run_at = now + 15s, last_outcome NOT_FOUND
@Test void inquiryFailureStaysUnknown()                 // 조회 Failed → INQUIRY_FAILED, 백오프
@Test void claimedVersionMatchesCommittedDatabaseVersion()
    // claimNext 반환 후 별도 트랜잭션에서 recovery_task.version 조회 == claimed.version()
    // 알림이 함께 기록되는 경우(30분 경과 작업)도 같은 단언
@Test void firstClaimCanApplyResultWithoutReclaim()     // 최초 선점 한 번으로 apply(Approved) → DONE, entry 1 (재선점 없이)
@Test void legacyNotFoundFinalStaysUnknown()            // gateway_contract=LEGACY 행 → UNKNOWN, LEGACY_NOT_FOUND_FINAL, 원장 0, 같은 주문 새 결제 409
@Test void amountMismatchStaysUnknown()                 // @ParameterizedTest: 조회 Approved(다른 금액)와 Declined(다른 금액) 각각
    // → UNKNOWN, AMOUNT_MISMATCH, 원장 0, FAILED 아님, 같은 주문 409, WARN 1회(금액·extTxId·declineCode 미포함), 두 번째 실행 WARN 추가 없음
@Test void staleWorkerResultIsDiscarded()               // A claim → lease 만료로 시계 이동 → B claim·확정 → A apply(NotFound): DONE 유지, entry 1, retry·next_run_at 불변
@Test void lateUnknownInvalidatesClaimAndAllowsEarlyReclaim()
    // Task 5 Codex 리뷰 M-3. 실제 JPA 커밋과 TestTime 사용. 시각은 TX1 기준
    // 10s: A가 claim(lease 40s까지) 커밋, 커밋된 version 보관, A의 반영은 대기
    // 11s: 늦은 TX2 Unknown 커밋 → task version 증가, lease_owner·lease_until NULL,
    //      task next_run_at = attempt next_check_at = 16s, retry_count 유지
    // 16s 직전(16s − 1μs): claimNextDue 비어 있음(재선점 불가)
    // 16s: B가 claim 성공(기존 만료 예정 40s보다 먼저)
    // 17s: B가 Approved 반영 → PAID, DONE, entry 1
    // 18s: A의 늦은 NotFound 반영 → 폐기. 결제 상태, 원장, task version, retry_count, next_run_at 불변
@Test void completionBeforeWorkerApplyWins()            // claim 후 TX2가 승인 확정 → 작업자 apply 무시, entry 1, DONE
@Test void lateCompletionAfterWorkerUnknownIsIgnored()  // 작업자가 UNKNOWN으로 바꾼 뒤 TX2 Approved → 무시, 다음 runOnce로 PAID
@Test void concurrentWorkersResolveEachTaskOnce()       // 작업 10개, runOnce 2개 동시 → inquireCalls 10, entry 10, 모두 DONE
@Test void alertIsLoggedOnceEvenWhenApplyKeepsRollingBack()
    // 반영이 매번 실패(원장 source_ref 선점), 30분 경과 후 runOnce 3회.
    // 매 회 사이 시계를 task-lease(30s)보다 길게(31s) 옮겨 실제로 재선점되게 한다.
    // 선점·반영 시도 3회를 spy 호출 수로 확인 → WARN 1회, alerted_at 첫 값 유지, lastOutcome null인 첫 알림도 로그 형식 정상
@Test void claimSkipsTasksNotDueOrLeased()

// RecoveryLockingTest extends IntegrationTest — 실제 MySQL 잠금 순서 검증, 모든 대기 10초 제한
@Test void claimDoesNotDeadlockWithCompletionHoldingAttempt()
    // TX2(applyResult)를 Attempt 잠금 직후 래치로 멈춤(작업 행은 아직 잠그지 않은 상태)
    // 그동안 claimNext 실행 → 작업 행 선점과 조회 정보 읽기가 제한 시간 안에 커밋된다(Attempt 잠금을 기다리지 않음)
    // TX2 재개 → 작업 행 대기 없이 완료(선점 커밋 후) → 승인 확정, 작업 DONE
    // 이어서 선점자의 apply(NotFound) → 무시(version 불일치), entry 1, DONE 유지

// RecoverySchedulerTest — 별도 컨텍스트
@Test void schedulerBeanIsAbsentWhenDisabled()          // IntegrationTest 기본 컨텍스트: RecoveryScheduler 빈 없음
@Test void schedulerAutomaticallyRecoversDueTask()
    // @SpringBootTest(properties = {"payment.recovery.enabled=true", "payment.recovery.poll-interval=200ms"})
    // + @DirtiesContext(AFTER_CLASS)로 종료 시 컨텍스트를 닫아 공유 DB를 계속 폴링하지 않게 한다
    // 기한이 된 SENDING 작업 준비(Mock에 승인 존재), runOnce 직접 호출 없이 10초 안에 PAID, DONE, entry 1
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests 'com.paymentlab.recovery.*'` → 컴파일 실패

- [ ] **Step 3: 구현** — 위 Interfaces 대로. 반영 검사 실패나 예외는 운영 로그에 ID와 사유만 남기고 다음 작업으로 넘어간다(한 작업의 실패가 실행 전체를 멈추지 않는다).

- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 이어서 `./gradlew test` 전체 PASS

- [ ] **Step 5: 커밋** — `git commit -m "복구 작업자: 한 건씩 선점·조회·반영, 백오프와 장기 미확정 알림"`

---

### Task 8: 인수 테스트 T03·T04·확정 미처리, Mock 재시작, 문서

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/RecoveryAcceptanceTest.java`, `src/test/java/com/paymentlab/acceptance/MockRestartAcceptanceTest.java`
- Modify: `docs/spec/decisions.md`("Phase 2a" 절), `README.md`(로컬 실행: Mock DB, MySQL healthcheck, 시계 조정은 운영 프로필에서 꺼짐, 복구 설정)
- Test: 위 두 파일

**Interfaces:**
- Consumes: Phase 1 결제 API(`POST`·`GET /v1/payments`), Task 7 `RecoveryWorker.runOnce`, Task 3 `TestTime`·`MockGatewayClient`

- [ ] **Step 1: 테스트 작성** (`@SpringBootTest(webEnvironment = RANDOM_PORT)`, JDK `HttpClient`, `IntegrationTest` 상속)

```java
@Test void t03_responseLostIsRecoveredToPaid()
    // authToken "mock-delay-3000" → 202 UNKNOWN, entry 0, Mock approvedCount 1
    // advance(5s) → runOnce → GET 200 PAID, entry 1, authorizeCalls 1, inquireCalls 1
@Test void t04_transactionFailureIsRecoveredWithoutReauthorization()
    // PaymentCompletion.applyResult가 첫 호출에 예외 → 202 PROCESSING, Attempt SENDING, 작업 PENDING
    // advance(10s) → runOnce → PAID, entry 1, authorizeCalls 1(재승인 0)
@Test void notSentIsProvenAfterWindowAndOrderCanBePaidAgain()
    // gateway.authorize가 첫 호출에 예외(전송 전 중단) → 202 PROCESSING, Mock 행 없음
    // advance(10s) → runOnce → UNKNOWN(NOT_FOUND); advance(5m) → runOnce → GET FAILED
    // 같은 주문 다른 키 POST → 201 PAID; Mock에 원 requestId로 직접 승인 → 410
```

`MockRestartAcceptanceTest`는 `IntegrationTest`의 공유 Mock을 건드리지 않는다. 공유 Mock을 재시작하면 매핑 포트가 바뀌어 기존 Spring 컨텍스트가 옛 주소를 쓰고, 메모리 통계와 Mock 시계도 초기화되기 때문이다. Spring 컨텍스트 없이 Testcontainers만 쓴다.

```java
@Test void mockRestartKeepsApprovalForInquiry()
    // 공유 MySQL에 전용 데이터베이스 mockpg_restart를 쓰는 전용 Mock 컨테이너 A 시작 → 승인 1건(requestedAt = 현재)
    // A 종료 → 같은 DB로 전용 Mock 컨테이너 B 시작 → B의 새 주소로 원 requestId 조회
    // = APPROVED, 같은 extTxId와 금액; mockpg_restart.mock_authorization 행 1건; B의 authorizeCalls 0
```

- [ ] **Step 2: 실행** — Run: `./gradlew :test --tests '*RecoveryAcceptanceTest' --tests '*MockRestartAcceptanceTest'` → 4 PASS(RecoveryAcceptanceTest 3, MockRestartAcceptanceTest 1). 5회 연속 확인: `for i in 1 2 3 4 5; do ./gradlew :test --tests '*RecoveryAcceptanceTest' --tests '*MockRestartAcceptanceTest' --tests '*PaymentConcurrencyAcceptanceTest' --tests '*RecoveryLockingTest' --rerun-tasks -q || break; done`. 실패하면 테스트를 고치기 전에 앱 동작(락 순서, version 검사, 시계 동기화)을 먼저 조사한다

- [ ] **Step 3: 문서** — `decisions.md`에 "Phase 2a" 절: 계약 버전(LEGACY/WINDOWED), 유효 기한과 만료 경계, Mock 판정 원자성, 금액 대조, 작업 lease와 중복 조회 범위, 알림 한계, FK(M-6) 2b 이월 사유. README에 Mock DB와 로컬 실행 순서 변경 반영

- [ ] **Step 4: 전체 빌드** — Run: `./gradlew clean build` → BUILD SUCCESSFUL. 로컬 확인: 기존 볼륨은 보존하고, **빈 볼륨으로 최초 기동**을 따로 확인한다(`docker compose -p payment-lab-fresh up -d --build`처럼 다른 프로젝트 이름을 써서 새 볼륨으로 띄운다). MySQL healthcheck 통과 후 Mock이 Flyway로 `mockpg`를 만들고 승인 요청에 응답하는지 확인한다. 이어서 `bootRun`(local) → 주문 삽입 → `curl` 결제 201 PAID → 정리(`docker compose -p payment-lab-fresh down -v`로 확인용 볼륨만 지운다. 기본 프로젝트 볼륨은 유지)

- [ ] **Step 5: 커밋** — `git commit -m "T03·T04·확정 미처리 인수 테스트와 Phase 2a 결정 기록"`
