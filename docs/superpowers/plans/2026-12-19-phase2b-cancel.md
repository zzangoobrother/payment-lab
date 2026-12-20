# Phase 2b 카드 전액 취소와 복구 작업 격리 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 카드 단독 결제를 전액 취소하고, 결과를 모르는 취소를 CANCELING으로 두었다가 작업자가 취소 요청 ID로 조회해 확정한다(T08a). 앱이 반영하지 못한 복구 작업은 재예약하고, 연속 실패하면 PARKED로 격리한다. 운영 API로 이런 작업을 보고 다시 시도한다.

**Architecture:** Mock A가 취소 판정을 `mock_cancellation`의 cancelRequestId 행 하나로 고정하고, 원거래(`mock_authorization`) 행 잠금으로 같은 원거래의 판정을 한 줄로 세운다. 앱은 승인과 같은 TX1 → 호출 → TX2 구조로 취소한다. 복구 작업자는 선점·lease·알림·격리를 공유하고, `task_type`별 처리기(승인 조회·취소 조회)가 조회와 반영을 맡는다. 반영 실패는 별도 짧은 트랜잭션(`RecoveryFailureRecorder`)이 기록한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0(webmvc, data-jpa, jdbc, validation, flyway), MySQL 9.7, Flyway, Spring `RestClient`(JDK HttpClient), Testcontainers 2.0.5(공유 `Network`), JUnit 5, AssertJ

**Spec:** `docs/superpowers/specs/2026-12-19-phase2b-cancel-design.md`(이하 "설계 §n"), 설계 리뷰 `docs/superpowers/reviews/2026-12-19-phase2b-cancel-design-review.md`, `docs/spec/decisions.md`, 2a 설계 `docs/superpowers/specs/2026-12-18-phase2a-recovery-design.md`(이하 "2a §n").

## Global Constraints

- 코드 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 모든 커밋 메시지 마지막 줄: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`
- Spring Boot 4.x·Jackson 3(`tools.jackson.*`)·Testcontainers 2.x API를 쓴다. 이름이 3.x 예제와 다르면 Context7이나 jar 메타데이터로 확인한다. Lombok 금지.
- 결제사 호출(승인·취소·조회)은 DB 트랜잭션 밖에서 한다. 락 순서는 Payment → Leg → Attempt → recovery_task. 작업자 선점 트랜잭션과 실패 기록기, 운영 재시도는 **recovery_task만** 잠근다. 다른 행은 잠금 없이 읽는다.
- 확정 근거는 검증을 통과한 명시적 결과(금액 일치)와 `WINDOWED` 시도의 `NOT_FOUND_FINAL`뿐이다. 조회 실패, NOT_FOUND, PENDING, 금액 불일치, `CONFLICT`, 409, 4xx/5xx, timeout은 미확정이다. 복구 중 승인·취소를 다시 보내지 않는다.
- 격리(PARKED)는 앱 반영 실패에만 쓴다(설계 §5.6 표). 결제사 미확정은 격리하지 않는다.
- 금액은 `Money`만. 시각은 주입된 `Clock`에서 트랜잭션마다 한 번 읽는다. Attempt `created_at`과 `requestedAt`은 마이크로초로 절삭한다.
- authToken, 운영 토큰, 예외 메시지, 요청 본문, 결제사 응답 값(extTxId, cancelExtTxId, declineCode, rejectCode, 금액)은 로그·오류 응답·운영 API 응답에 넣지 않는다. 로그에는 ID, 상태, 유형, 사유 코드, 횟수, 경과 시간만 넣는다. SQL 실패 로그는 `SqlFailureSummary`를 쓰고, 새 제약 이름은 허용 목록에 넣는다.
- 스키마: 앱은 `V4`부터(V1~V3 수정 금지), Mock은 `V2`부터.
- 수치: 유효 기한 기본 5분(승인과 공유, `mockpg.authorization-window`), 취소 SENDING lease 10초(승인과 같은 `PaymentAttempt.SENDING_LEASE`), TX2 Unknown 첫 조회 5초, 조회 간격 5초 → 15초 → 1분 → 5분(상한) ±20% jitter, 장기 미확정 알림 30분, 반영 실패 격리 상한 `max-apply-failures` 기본 3, 반영 실패 백오프는 같은 표를 쓰되 **증가 전 실패 횟수**를 넘긴다(`RecoveryBackoff.nextDelay(applyFailureCount)`, 증가 전 값. 첫 실패 0 → 5초, 두 번째 1 → 15초, 2 → 60초, 3 이상 → 300초. 계획 리뷰 M-3). 승인 조회의 `retry_count + 1` 계산은 바꾸지 않는다. 운영 목록 `size` 상한 100.
- 응답 코드(설계 §5.3): 취소 완료 200, 처리 중 202, 거절 422 `CANCEL_REJECTED`, 미확정·실패 결제 409 `PAYMENT_NOT_CANCELABLE`, POINT 포함 409 `CANCEL_NOT_SUPPORTED`, 같은 키 다른 결제 409 `IDEMPOTENCY_KEY_REUSED`. 운영 API 인증 실패 401.
- 빌드 명령은 프로젝트 루트(`/Users/choeseongang/IdeaProjects/payment-lab`)에서 `./gradlew`. 앱 집중 테스트는 `./gradlew :test --tests '...'`, Mock 테스트는 `./gradlew :mock-gateway:test --tests '...'`. Docker가 실행 중이어야 한다.
- 작업 브랜치: `feature/phase2b-cancel`(현재 `feature/phase2a-recovery`의 `a9e6f41`에서 분기). 2a 브랜치가 `main`에 병합되면 `main` 위로 rebase한다.

## Review Focus

1. **취소 API 경로의 잘못된 ID**(없는 결제, 숫자가 아닌 ID, 음수) → 404 `PAYMENT_NOT_FOUND` 또는 400이고 멱등 행이 남지 않는다. Task 6 `cancelUnknownPaymentIs404WithoutIdempotencyRow`, `cancelNonNumericIdIs400`.
2. **같은 Idempotency-Key를 결제 생성과 취소에 함께 쓸 때** → operation이 달라 서로 충돌하지 않는다. Task 6 `sameKeyForPayAndCancelDoesNotCollide`.
3. **취소된 결제에 결제 생성 요청을 같은 키로 재생할 때** → CANCELED는 최종 상태라 200, 새 결제 없음. Task 6 `payReplayOfCanceledPaymentIs200`.
4. **운영 API의 잘못된 필터**(없는 enum 값, `size` 0·101, `from > to`, 잘못된 시각 형식) → 400, 500이 아니다. Task 9 `invalidFiltersAre400`.
5. **운영자 ID 헤더가 형식에 맞지 않을 때**(65자, 공백, 허용 외 문자) 또는 토큰 앞뒤 공백 → 401, 감사 로그 없음. Task 9 `malformedOperatorIdIs401`, `tokenWithWhitespaceIs401`.

---

## 파일 구조

```
mock-gateway/src/main/resources/db/migration/V2__mock_cancellation.sql
mock-gateway/src/main/resources/application.yml                 # fault-injection-enabled
mock-gateway/src/main/java/com/mockpg/
  CancellationStore.java           # 원거래 잠금, cancelRequestId 행 판정, 조회, HOLD 해제
  CancellationController.java      # POST /v1/cancellations
  CancellationInquiryController.java # GET /v1/cancellations/{id}
  CancellationFaults.java          # 원거래 ID별 1회용 동작 예약(메모리)
  FaultAdminController.java        # /admin/cancellation-faults, release
  AdminController.java, ResetAdminController.java  # stats·reset 확장
src/main/resources/db/migration/V4__cancel_and_parking.sql
src/main/java/com/paymentlab/
  gateway/port/{CancellationRequest, CancellationInquiryRequest, CancelResult,
                CancellationInquiryResult, PaymentGateway}.java
  gateway/adapter/HttpPaymentGateway.java
  payment/domain/{PaymentStatus, LegStatus, CancelEvidence, Payment, PaymentLeg,
                  PaymentAttempt, PaymentEntry, PaymentErrorCode}.java
  payment/application/{CancelCommand, CancelOutcome, CancelPreparation, PreparedCancel,
                       CancelCompletion, CancelService, RecoveryScheduling}.java
  payment/api/{PaymentController, PaymentErrorHandler}.java
  shared/idempotency/PayloadHasher.java
  recovery/domain/{RecoveryTask, RecoveryTaskState, RecoveryOutcome, ApplyFailure}.java
  recovery/application/{RecoveryHandler, AuthorizationInquiryHandler, CancellationInquiryHandler,
                        RecoveryGuard, RecoveryApplier, CancellationRecoveryApplier,
                        RecoveryFailureRecorder, ClaimedTask, RecoveryClaimer, RecoveryWorker,
                        RecoveryTaskService, RecoveryProperties}.java
  ops/api/{OpsRecoveryTaskController, OpsAuthInterceptor, OpsWebConfig, OpsErrorHandler}.java
  ops/application/{OpsProperties, OpsRecoveryTaskService, RecoveryTaskView, RecoveryTaskFilter}.java
  ops/domain/OpsAuditLog.java, ops/infrastructure/OpsAuditLogRepository.java
src/test/java/com/paymentlab/support/{MockGatewayClient, RecoveryScenarios, IntegrationTest}.java
```

---

### Task 1: Mock 취소 요청 API, 원거래 잠금, 장애 주입

**Files:**
- Create: `mock-gateway/src/main/resources/db/migration/V2__mock_cancellation.sql`, `mock-gateway/src/main/java/com/mockpg/{CancellationStore,CancellationController,CancellationFaults,FaultAdminController}.java`
- Modify: `mock-gateway/src/main/java/com/mockpg/{AdminController,ResetAdminController,StoreHooks}.java`, `mock-gateway/src/main/resources/application.yml`, `src/test/java/com/paymentlab/support/{MockGatewayClient,IntegrationTest}.java`(`MOCKPG_ADMIN_FAULT_INJECTION_ENABLED=true`, Stats 확장)
- Test: `mock-gateway/src/test/java/com/mockpg/CancellationControllerTest.java`, `mock-gateway/src/test/java/com/mockpg/FaultInjectionDisabledTest.java`

**Interfaces:**
- Produces (DB, Mock V2):
  - `mock_cancellation(cancel_request_id VARCHAR(64) utf8mb4_0900_bin PK, original_ext_tx_id VARCHAR(64) utf8mb4_0900_bin NOT NULL, status VARCHAR(16) NOT NULL, amount BIGINT NULL, cancel_ext_tx_id VARCHAR(64) NULL, reject_code VARCHAR(64) NULL, requested_at DATETIME(6) NOT NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL, canceled_original_ext_tx_id VARCHAR(64) utf8mb4_0900_bin GENERATED ALWAYS AS (CASE WHEN status = 'CANCELED' THEN original_ext_tx_id END) STORED, CONSTRAINT uk_mock_cancellation_canceled_original UNIQUE (canceled_original_ext_tx_id))`. status ∈ `CANCELED`, `REJECTED`, `NOT_PROCESSED`, `CONFLICTED`, `PENDING`. `amount`는 조회 tombstone·`CONFLICTED`(조회 경로)에서 NULL.
  - `ALTER TABLE mock_authorization MODIFY COLUMN ext_tx_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL, ADD CONSTRAINT uk_mock_authorization_ext_tx_id UNIQUE (ext_tx_id)`. **비교 규칙 통일(계획 리뷰 H-1)**: V1의 `ext_tx_id`는 서버 기본 collation(`utf8mb4_0900_ai_ci`, 대소문자 무시)을 따른다. 그대로 두면 `a-abc123`으로 원거래 `A-abc123`을 찾아 잠그면서도 `mock_cancellation`(bin)에서는 기존 성공 취소를 놓쳐 두 번째 성공 취소가 생긴다. V1 파일은 수정하지 않는다.
  - 승인 행을 찾은 뒤의 모든 비교·저장(기존 성공 취소 확인, `original_ext_tx_id` 저장)은 **요청 문자열이 아니라 잠근 승인 행의 `ext_tx_id`** 를 쓴다. POST, 조회 tombstone, HOLD 해제 모두 같은 규칙이다.
- Produces (HTTP):
  - `POST /v1/cancellations` 본문 `{"cancelRequestId","originalExtTxId","amount","requestedAt"}`. 200 `{"cancelRequestId","status":"CANCELED"|"REJECTED","cancelExtTxId","rejectCode","amount"}`, HOLD 행이면 202 `{"cancelRequestId","status":"PENDING"}`, 409 `{"code":"ALREADY_CANCELED"}` 또는 `{"code":"REQUEST_ID_CONFLICT"}`, 기한 밖 410 `{"code":"CANCELLATION_WINDOW_EXPIRED"}`, 형식 오류 400.
  - `POST /admin/cancellation-faults` 본문 `{"originalExtTxId","action":"DELAY_AFTER_SAVE"|"REJECT"|"HOLD"|"DROP_BEFORE_SAVE","delayMillis"}` → 204. `POST /admin/cancellation-faults/release` 본문 `{"cancelRequestId"}` → 200 `{"status"}`. `mockpg.admin.fault-injection-enabled=false`(기본)면 404.
  - `GET /admin/stats`에 `cancelCalls`, `canceledCount` 추가. `POST /admin/reset`은 `mock_cancellation`과 예약도 지운다.
- Produces (Java): `CancellationStore.cancel(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt) : CancelDecision` — sealed `Recorded(CancelView)`, `Held(String cancelRequestId)`, `AlreadyCanceled()`, `RequestConflict()`, `Expired()`. `CancellationStore.release(String cancelRequestId) : CancelView`. `record CancelView(String cancelRequestId, String status, String cancelExtTxId, String rejectCode, Long amount)`.
- Produces (테스트 지원, 앱): `MockGatewayClient.armCancellationFault(String originalExtTxId, String action, long delayMillis)`, `releaseCancellation(String cancelRequestId) : String`, `cancelStatus(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt) : int`, `Stats(long authorizeCalls, long approvedCount, long inquireCalls, long cancelCalls, long canceledCount, long cancelInquireCalls)`(`cancelInquireCalls`는 Task 2가 채운다. 이 Task에서는 0).

- [ ] **Step 1: 실패하는 테스트 작성** (`MockDatabaseTest` 상속, 각 테스트 전 reset. 원거래는 `/v1/authorizations`로 먼저 승인해 extTxId를 얻는다)

```java
@Test void cancelApprovedOriginalReturnsCanceled()          // 200 CANCELED, cancelExtTxId 비어 있지 않음, amount = 원거래 금액, canceledCount 1
@Test void sameCancelRequestIdReplaysStoredDecision()       // 두 번째 요청 → 같은 cancelExtTxId, cancelCalls 2, 행 1개
@Test void sameCancelRequestIdDifferentContentIs409()       // amount 또는 originalExtTxId가 다름 → 409 REQUEST_ID_CONFLICT
@Test void caseVariantOriginalIdIsNotFound()                // 원거래 "A-abc"를 "a-abc"로 취소 → REJECTED(ORIGINAL_NOT_APPROVED), 원거래 미잠금 (H-1)
@Test void caseVariantRetryAfterCancelDoesNotCancelTwice()  // "A-abc" 취소 성공 뒤 다른 id로 "a-abc" → 성공 취소 1건 유지(canceledCount 1) (H-1)
@Test void unknownOriginalIsRejected()                      // 200 REJECTED, rejectCode ORIGINAL_NOT_APPROVED, amount = 요청 금액
@Test void partialAmountIsRejected()                        // 200 REJECTED, AMOUNT_NOT_FULL
@Test void secondCancelOfCanceledOriginalIsConflictedRow()  // 다른 id → 409 ALREADY_CANCELED, 행 status CONFLICTED, 재요청도 409
@Test void conflictIsCheckedBeforeWindow()                  // 이미 취소된 원거래에 기한 밖 새 id → 409, 행 CONFLICTED(NOT_PROCESSED 아님)
@Test void expiredCancelIs410AndRecordsNotProcessed()       // 시계 = requestedAt+5m+1μs → 410, 행 NOT_PROCESSED
@Test void exactlyAtWindowIsAccepted()                      // 시계 = requestedAt+5m → 200 CANCELED
@Test void concurrentCancelsOfSameOriginalCanceledOnce()    // 서로 다른 id 두 건을 StoreHooks로 잠금 대기 지점에서 겹치게 → CANCELED 1, 409 1
@Test void faultRejectStoresRejected()                      // REJECT 예약 → 200 REJECTED(TEST_REJECT, 요청 금액), 예약 소비 후 다음 id는 정상
@Test void faultHoldStoresPendingRow()                      // HOLD → 202, 행 PENDING, 재요청 202, release → CANCELED
@Test void faultDelayAfterSaveDelaysResponse()              // delayMillis 1500 → 응답 지연 ≥ 1500ms, 행은 응답 전에 커밋돼 있음(지연 중 DB 조회로 확인)
@Test void faultDropBeforeSaveWritesNothing()               // 503, 행 없음
```
`FaultInjectionDisabledTest`: 기본 속성 → `POST /admin/cancellation-faults` 404.

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :mock-gateway:test --tests '*Cancellation*' --tests '*FaultInjection*'` → 컴파일 실패 또는 FAIL

**같은 id 행이 있을 때의 재생 규칙(계획 리뷰 M-1).** 조회 경로가 만든 `NOT_PROCESSED`·`CONFLICTED` 행은 `amount`가 NULL이다. 금액 비교를 먼저 하면 저장된 판정 대신 409 `REQUEST_ID_CONFLICT`가 나가므로 다음 순서로 판정한다.
  1. 저장된 `original_ext_tx_id`와 요청 값이 다르면 409 `REQUEST_ID_CONFLICT`
  2. `NOT_PROCESSED`이고 저장 금액 NULL이면 410 `CANCELLATION_WINDOW_EXPIRED`
  3. `CONFLICTED`이고 저장 금액 NULL이면 409 `ALREADY_CANCELED`
  4. 저장 금액이 있으면 같을 때 저장된 판정을 재생(PENDING은 202, NOT_PROCESSED는 410, CONFLICTED는 409, 그 외 200), 다르면 409 `REQUEST_ID_CONFLICT`

- [ ] **Step 3: 구현** — `CancellationStore`는 2a `AuthorizationStore`와 달리 `TransactionTemplate`(READ_COMMITTED) 한 트랜잭션에서 판정한다: 같은 id 행 조회 → 원거래 `SELECT ... FROM mock_authorization WHERE ext_tx_id = ? FOR UPDATE` → 같은 id 행 재조회(잠금 대기 중 들어온 요청 대비) → 설계 §5.1 표 순서(충돌 → 기한 → 원거래 상태 → 금액 → 성공)로 판정·INSERT. 원거래 행이 없으면 잠금 없이 `REJECTED`. 기본키 중복은 행을 다시 읽어 그 판정으로 응답한다. `StoreHooks`에 `afterOriginalLocked(String cancelRequestId)`를 추가해 테스트가 경합을 만든다. `DELAY_AFTER_SAVE`는 커밋 **뒤** 컨트롤러에서 sleep한다. `CancellationFaults`는 `ConcurrentHashMap<String, Fault>`이고 `take(originalExtTxId)`가 원자적으로 꺼낸다. 원거래 잠금 전에 꺼내되, 같은 id 행이 이미 있으면 예약을 소비하지 않는다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :mock-gateway:test` → 전부 PASS(2a 테스트 포함). 이어서 `./gradlew :test --tests '*MockRestartAcceptanceTest'` → PASS(`Stats` 확장 후 기존 사용처 컴파일)

- [ ] **Step 5: 커밋** — `git commit -m "Mock 취소 요청 API: 원거래 잠금으로 판정 직렬화, 충돌 우선 판정, 취소 장애 주입"`

---

### Task 2: Mock 취소 조회 API

**Files:**
- Create: `mock-gateway/src/main/java/com/mockpg/CancellationInquiryController.java`
- Modify: `mock-gateway/src/main/java/com/mockpg/{CancellationStore,AdminController}.java`
- Test: `mock-gateway/src/test/java/com/mockpg/CancellationInquiryControllerTest.java`

**Interfaces:**
- Consumes: Task 1 `CancellationStore`, `mock_cancellation`
- Produces (HTTP): `GET /v1/cancellations/{cancelRequestId}?requestedAt=&originalExtTxId=` → 200 `{"cancelRequestId","status","cancelExtTxId","rejectCode","amount"}`, status ∈ `CANCELED`, `REJECTED`, `NOT_FOUND`, `NOT_FOUND_FINAL`, `PENDING`, `CONFLICT`. 저장된 행의 `original_ext_tx_id`가 쿼리와 다르면 400. `requestedAt`·`originalExtTxId` 누락·빈 값·형식 오류 400. HEAD 405(`Allow: GET`), 200 응답에 `Cache-Control: no-store`. `cancelInquireCalls` 통계.
- Produces (Java): `CancellationStore.inquire(String cancelRequestId, String originalExtTxId, Instant requestedAt) : CancelView`(status는 위 조회 값).

- [ ] **Step 1: 실패하는 테스트 작성**

```java
@Test void canceledRowIsReturnedWithAmount()               // CANCELED, cancelExtTxId, amount
@Test void rejectedRowIsReturnedWithAmount()               // REJECTED, rejectCode, amount
@Test void missingWithinWindowIsNotFoundAndWritesNothing() // NOT_FOUND, 행 없음
@Test void missingAfterWindowIsNotFoundFinalTombstone()    // NOT_FOUND_FINAL, 행 NOT_PROCESSED, 이후 같은 id POST → 410
@Test void postAfterInquiryCreatedRowsFollowsReplayRules()  // (M-1) 조회가 만든 NOT_PROCESSED 행에 같은 id·원거래 POST → 410, CONFLICTED 행 → 409 ALREADY_CANCELED, 원거래가 다른 POST → 409 REQUEST_ID_CONFLICT. 세 경우 모두 행 불변
@Test void missingAfterWindowWithCanceledOriginalIsConflict() // 원거래가 다른 id로 CANCELED → CONFLICT, 행 CONFLICTED(설계 H-1)
@Test void conflictedRowIsConflict()                       // Task 1의 409 뒤 조회 → CONFLICT
@Test void heldRowStaysPendingAfterWindow()                // HOLD → 기한 뒤 조회도 PENDING, tombstone 없음, release 뒤 CANCELED
@Test void originalMismatchIs400()                         // 저장 행과 다른 originalExtTxId → 400
@Test void missingParametersAre400()                       // requestedAt·originalExtTxId 각각 누락·빈 값·epoch 숫자
@Test void headIs405()                                     // Allow: GET
@Test void tombstoneAndCancelOfOtherIdRaceIsConsistent()   // X 취소 성공과 Y 기한 후 조회를 afterOriginalLocked로 교차 → (Y CONFLICT) 또는 (Y NOT_FOUND_FINAL이고 X CANCELED), 모순 조합 없음
@Test void sameIdCancelAndInquiryRaceIsConsistent()        // 같은 id로 기한 경계 취소·조회 동시 → 먼저 들어간 행이 두 응답 결정
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :mock-gateway:test --tests '*CancellationInquiryControllerTest'` → FAIL

- [ ] **Step 3: 구현** — 설계 §5.1 "판정 순서" 1~3을 따른다. 1·2단계는 잠금 없이 읽고, 3단계만 Task 1과 같은 트랜잭션·원거래 잠금 경로를 쓴다. 컨트롤러 형식 검증은 2a `InquiryController`·`RequestedAtParser`를 재사용한다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :mock-gateway:test` → 전부 PASS

- [ ] **Step 5: 커밋** — `git commit -m "Mock 취소 조회 API: 원거래 기준 충돌 확인 뒤 tombstone, HOLD 유지"`

---

### Task 3: 복구 작업자 처리기 구조 (동작 변경 없음)

**Files:**
- Create: `src/main/java/com/paymentlab/recovery/application/{RecoveryHandler,AuthorizationInquiryHandler,RecoveryGuard}.java`
- Modify: `src/main/java/com/paymentlab/recovery/application/{ClaimedTask,RecoveryClaimer,RecoveryWorker,RecoveryApplier}.java`, `src/test/java/com/paymentlab/recovery/application/{RecoveryWorkerTest,RecoveryLockingTest}.java`(생성자·접근자 호출부만)

**Interfaces:**
- Produces:
  - `record ClaimedTask(long taskId, long attemptId, String taskType, String operation, long version, String owner, String provider, String merchantRequestId, Instant requestedAt, String originalExtTxId, Optional<RecoveryAlert> alert)` — `originalExtTxId`는 승인 작업에서 null. 편의 메서드 `InquiryRequest authorizationInquiry()`.
  - `interface RecoveryHandler<R> { String taskType(); R inquire(ClaimedTask claimed); void apply(ClaimedTask claimed, R result); }` — `apply`는 자기 트랜잭션(READ_COMMITTED)을 연다.
  - `AuthorizationInquiryHandler implements RecoveryHandler<InquiryResult>`(taskType `INQUIRE_AUTHORIZATION`, 조회는 `gateway.inquire`, 반영은 `RecoveryApplier.apply`에 위임).
  - `final class RecoveryGuard { static String discardReason(ClaimedTask, Payment, PaymentLeg, PaymentAttempt, RecoveryTask, Set<PaymentStatus> openPayment, Set<LegStatus> openLeg) }` — 2a `RecoveryApplier.discardReason`의 검사 순서를 그대로 옮기고 Payment·Leg 허용 상태만 인자로 받는다.
  - `RecoveryWorker`는 `List<RecoveryHandler<?>>`를 주입받아 `taskType`으로 고른다. 알 수 없는 유형은 이 Task에서는 ERROR 로그 후 다음 작업으로 넘어간다(Task 8에서 반영 실패로 바꾼다).

- [ ] **Step 1: 기준선 기록** — Run: `./gradlew :test` → 통과 수 기록(2a 최종 리뷰 기준 앱 258)

- [ ] **Step 2: 구현** — 동작을 바꾸지 않는다. `RecoveryClaimer`는 Attempt의 `operation()`을 `ClaimedTask`에 담는다. 승인 작업의 `originalExtTxId`는 null이다.

- [ ] **Step 3: 회귀 확인** — Run: `./gradlew :test` → Step 1과 같은 수 PASS. `git diff --stat src/test`에서 바뀐 줄이 `ClaimedTask` 생성자·`request()` 호출부뿐인지 확인한다(단언 변경 0)

- [ ] **Step 4: 커밋** — `git commit -m "복구 작업자를 작업 유형별 처리기 구조로 분리(동작 변경 없음)"`

---

### Task 4: V4 스키마와 취소·격리 도메인

**Files:**
- Create: `src/main/resources/db/migration/V4__cancel_and_parking.sql`, `src/main/java/com/paymentlab/payment/domain/CancelEvidence.java`, `src/main/java/com/paymentlab/recovery/domain/ApplyFailure.java`
- Modify: `src/main/java/com/paymentlab/payment/domain/{PaymentStatus,LegStatus,Payment,PaymentLeg,PaymentAttempt,PaymentEntry}.java`, `src/main/java/com/paymentlab/gateway/adapter/GatewayProperties.java`(결제사 이름 규칙), `src/main/java/com/paymentlab/recovery/domain/{RecoveryTask,RecoveryTaskState,RecoveryOutcome}.java`, `src/main/java/com/paymentlab/shared/logging/SqlFailureSummary.java`(허용 목록), `src/test/java/com/paymentlab/support/IntegrationTest.java`(`TABLES_IN_DELETE_ORDER` 앞에 `ops_audit_log`)
- Test: `src/test/java/com/paymentlab/payment/domain/{PaymentTest,PaymentLegTest,PaymentAttemptTest,PaymentEntryTest}.java`, `src/test/java/com/paymentlab/gateway/adapter/GatewayConfigTest.java`, `src/test/java/com/paymentlab/recovery/domain/RecoveryTaskTest.java`, `src/test/java/com/paymentlab/recovery/infrastructure/V4MigrationTest.java`, `src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java`, `src/test/java/com/paymentlab/shared/logging/SqlFailureSummaryTest.java`

**Interfaces:**
- Produces (DB, V4):
  - `recovery_task` ADD `apply_failure_count INT NOT NULL DEFAULT 0`, `last_failure VARCHAR(32) NULL`, `parked_at DATETIME(6) NULL`, `CONSTRAINT chk_recovery_task_parked CHECK (state <> 'PARKED' OR parked_at IS NOT NULL)`.
  - `payment_entry` ADD `CONSTRAINT uk_payment_entry_leg_action UNIQUE (leg_id, action)`.
  - `ops_audit_log(id BIGINT AUTO_INCREMENT PK, operator_id VARCHAR(64) NOT NULL, action VARCHAR(32) NOT NULL, target_type VARCHAR(32) NOT NULL, target_id BIGINT NOT NULL, before_state VARCHAR(16) NOT NULL, after_state VARCHAR(16) NOT NULL, created_at DATETIME(6) NOT NULL, INDEX idx_ops_audit_log_target (target_type, target_id))`.
- Produces (도메인):
  - `PaymentStatus` + `CANCELING`, `CANCELED`. `isFinal()` = PAID, FAILED, CANCELED. `LegStatus` + `CANCELING`, `CANCELED`.
  - `enum CancelEvidence { GATEWAY_CANCEL_REJECTED, CONFIRMED_CANCEL_NOT_PROCESSED }`
  - `Payment.startCancel(Instant now)`(PAID → CANCELING), `Payment.markCanceled(PaymentLeg leg, PaymentAttempt cancelAttempt, PaymentEntry cancelEntry, Instant now)`(CANCELING → CANCELED, `markPaid`와 같은 근거 검사: Leg CANCELED, 활성 시도 = cancelAttempt, Attempt SUCCEEDED·operation CANCEL, Entry action CANCEL·sourceRef 일치, 금액 전부 일치), `Payment.restorePaid(CancelEvidence evidence, Instant now)`(CANCELING → PAID, evidence null이면 IllegalArgumentException).
  - `PaymentLeg.startCancel(long cancelAttemptId)`(APPROVED → CANCELING, 활성 시도 교체), `markCanceled()`(CANCELING → CANCELED), `restoreApproved(CancelEvidence)`(CANCELING → APPROVED).
  - `PaymentAttempt.cancelSending(long legId, int attemptNo, String provider, String merchantRequestId, Money amount, Instant now)`(operation `CANCEL`, WINDOWED, SENDING, lease 10초, 시각 절삭). `static final String CANCEL = "CANCEL"`. `sourceRef()`는 operation이 CANCEL이면 `"CANCEL:" + provider + ":" + extTxId`, AUTHORIZE면 기존 `provider + ":" + extTxId`(계획 리뷰 M-4). 두 형식이 겹치려면 provider가 `CANCEL`이어야 하므로, `GatewayProperties`의 결제사 이름 검증에 `^[A-Za-z0-9_-]{1,16}$`(콜론 금지)와 예약어 `CANCEL`(대소문자 무시) 금지를 추가한다. 기존 provider 값 `A`는 그대로 통과한다. `markNotSent`·`markRejected`·`markUnknown`·`markSucceeded`는 operation과 무관하게 동작한다.
  - `PaymentEntry.canceled(PaymentAttempt cancelAttempt, Instant now)`(SUCCEEDED·CANCEL Attempt만).
  - `RecoveryTaskState` + `PARKED`. `RecoveryOutcome` + `CANCEL_CONFLICT`. `enum ApplyFailure { APPLY_ROLLBACK, INQUIRY_EXCEPTION, UNKNOWN_TASK_TYPE, TASK_ATTEMPT_MISMATCH, TASK_OPERATION_MISMATCH, REQUEST_MISMATCH, MEMBERSHIP_MISMATCH, ATTEMPT_RESOLVED, PAYMENT_OR_LEG_NOT_OPEN }`.
  - `RecoveryTask.INQUIRE_CANCELLATION`, `static RecoveryTask inquireCancellation(long attemptId, Instant nextRunAt, Instant now)`.
  - `RecoveryTask.recordApplyFailure(ApplyFailure failure, int maxFailures, Instant nextRunAt, Instant now) : boolean` — 호출자(Task 8 기록기)는 `nextRunAt = now + backoff.nextDelay(증가 전 apply_failure_count)`를 넘긴다(PENDING만. 횟수 +1, `last_failure` 기록, lease 비움, `retry_count` 유지. 횟수 ≥ max면 PARKED·`parked_at = now`이고 true, 아니면 `next_run_at = nextRunAt`이고 false).
  - `complete`·`reschedule`은 `apply_failure_count`를 0으로 돌린다. `scheduleAfterUnknown`은 바꾸지 않는다(커밋된 반영이 아니므로).
  - `RecoveryTask.completeFromParked(Instant now)`(PARKED → DONE, 횟수 0, `parked_at`·`last_failure` 유지).
  - `RecoveryTask.retryNow(Instant now) : RetryResult`(`record RetryResult(RecoveryTaskState before, boolean changed)`. PENDING이고 `next_run_at`이 이미 `now`면 changed false로 아무것도 바꾸지 않는다. PARKED → PENDING·횟수 0·`parked_at` null·`next_run_at = now`. PENDING이고 lease 없음·만료 → `next_run_at = now`. 유효 lease면 IllegalStateException, DONE이면 IllegalStateException).
  - `SqlFailureSummary.ALLOWED_CONSTRAINTS` + `uk_payment_entry_leg_action`→`payment_entry`, `chk_recovery_task_parked`→`recovery_task`.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// PaymentTest
@Test void paidCanStartCancel()                       // PAID → CANCELING
@Test void onlyPaidCanStartCancel()                   // PROCESSING·UNKNOWN·FAILED·CANCELING·CANCELED → IllegalStateException
@Test void markCanceledRequiresEvidence()             // Leg·Attempt·Entry 각 조건 하나씩 어긋나면 거부, 상태 불변
@Test void restorePaidRequiresEvidence()              // null → IllegalArgumentException, CANCELING이 아니면 IllegalStateException
@Test void canceledIsFinal()                          // isFinal true
// PaymentLegTest
@Test void startCancelSwitchesActiveAttempt()         // APPROVED → CANCELING, activeAttemptId = 취소 Attempt
@Test void restoreApprovedKeepsCancelAttemptActive()  // CANCELING → APPROVED, activeAttemptId 그대로
// PaymentAttemptTest
@Test void cancelSendingIsWindowedWithLease()         // operation CANCEL, WINDOWED, createdAt 절삭, leaseUntil = +10s
@Test void cancelSourceRefHasCancelPrefix()           // "CANCEL:A:cx-1", 승인 "A:x-1" 유지
@Test void colonInExtTxIdDoesNotCollide()             // 승인 extTxId "CANCEL:cx-1"(→ "A:CANCEL:cx-1")와 취소 extTxId "cx-1"(→ "CANCEL:A:cx-1")이 다름. 같은 Leg가 아닌 두 Leg에 두 원장 모두 저장되고, 같은 취소 sourceRef 재저장은 uk_payment_entry_source_ref 위반 (M-4)
// GatewayConfigTest
@Test void providerNameRejectsColonAndReservedWord()  // "A:B", "cancel", "CANCEL" → 기동 실패, "A" 통과 (M-4)
// PaymentEntryTest
@Test void canceledEntryOnlyFromSucceededCancelAttempt()
// RecoveryTaskTest
@Test void applyFailureReschedulesUntilLimitThenParks() // max 3: 1·2회 PENDING·nextRunAt 설정·lease 비움·retryCount 불변, 3회 PARKED·parkedAt
@Test void completeAndRescheduleResetFailureCount()
@Test void scheduleAfterUnknownKeepsFailureCount()
@Test void parkedIsNotClaimable()                     // claim → IllegalStateException
@Test void completeFromParkedKeepsHistory()
@Test void retryNowFromParkedAndPending()             // 반환값 before = 이전 상태, changed true. next_run_at이 이미 now인 PENDING → changed false, 필드 불변
@Test void retryNowRejectsLeasedAndDone()
// V4MigrationTest
@Test void v4AddsColumnsWithDefaults()                // V3까지 적용한 DB에 행 삽입 → V4 후 apply_failure_count 0
@Test void entryLegActionIsUnique()                   // 같은 Leg에 CANCEL 두 행 → uk_payment_entry_leg_action 위반
@Test void parkedRequiresParkedAt()                   // chk_recovery_task_parked
// SqlFailureSummaryTest: 새 두 제약 이름이 허용 목록에서 정규 이름으로 출력
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*PaymentTest' --tests '*PaymentLegTest' --tests '*PaymentAttemptTest' --tests '*PaymentEntryTest' --tests '*RecoveryTaskTest' --tests '*V4MigrationTest' --tests '*SqlFailureSummaryTest'` → FAIL

- [ ] **Step 3: 구현** — 위 Interfaces대로. `V4MigrationTest`는 2a `V3MigrationTest`의 "특정 버전까지 Flyway 적용" 방식을 따른다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :test` → 전부 PASS(`SqlFailureSummaryTest`의 마이그레이션 대조 테스트가 V4 제약을 찾는지 포함)

- [ ] **Step 5: 커밋** — `git commit -m "V4 스키마와 취소·격리 도메인: CANCELING·CANCELED, 취소 Attempt·원장, PARKED와 반영 실패 기록"`

---

### Task 5: 결제사 취소 포트와 HTTP 어댑터

**Files:**
- Create: `src/main/java/com/paymentlab/gateway/port/{CancellationRequest,CancellationInquiryRequest,CancelResult,CancellationInquiryResult}.java`
- Modify: `src/main/java/com/paymentlab/gateway/port/PaymentGateway.java`, `src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java`
- Test: `src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java`(기존 승인·조회 테스트 방식의 스텁 서버)

**Interfaces:**
- Consumes: Task 1·2의 Mock HTTP 계약
- Produces:
  - `record CancellationRequest(String provider, String merchantRequestId, String originalExtTxId, Money amount, Instant requestedAt)`, `record CancellationInquiryRequest(String provider, String merchantRequestId, String originalExtTxId, Instant requestedAt)`
  - `sealed interface CancelResult { Canceled(String cancelExtTxId, Money amount); Rejected(String rejectCode, Money amount); Unknown(String reason); }`
  - `sealed interface CancellationInquiryResult { Canceled(String cancelExtTxId, Money amount); Rejected(String rejectCode, Money amount); NotFound(); NotFoundFinal(); Pending(); Conflict(); Failed(String reason); }`
  - `PaymentGateway.cancel(CancellationRequest) : CancelResult`, `PaymentGateway.inquireCancellation(CancellationInquiryRequest) : CancellationInquiryResult` — 예상 가능한 통신·응답 오류는 Unknown/Failed, 설정 오류·버그는 전파(기존 규칙)
  - 사유 코드(`reason`)는 기존 승인·조회 사유를 재사용한다. 새 코드가 생기면 `decisions.md` 사유 표에 추가한다.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
@Test void cancelCanceledIsParsed()                    // 본문에 cancelRequestId·originalExtTxId·amount·requestedAt ISO-8601 단언
@Test void cancelRejectedRequiresAmount()              // amount 누락·0·음수·소수·문자열 → Unknown
@Test void cancelNon200IsUnknown()                     // 202(PENDING), 409, 410, 503, 400 → Unknown
@Test void cancelTimeoutIsUnknown()
@Test void cancelRequestIdMismatchIsUnknown()
@Test void cancelCanceledWithoutExtTxIdIsUnknown()
@Test void inquireCancellationMapsAllStatuses()        // 6개 상태 → 각 결과 타입, 쿼리에 requestedAt·originalExtTxId
@Test void inquireCancellationValidationFailuresAreFailed() // 중복 키, 잘못된 Content-Type, 잘못된 UTF-8, 크기 초과, 본문 정지
@Test void unknownStatusIsFailed()
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*HttpPaymentGatewayTest'` → FAIL

- [ ] **Step 3: 구현** — 2a 조회 경로의 엄격 검증과 응답 크기 상한을 그대로 쓴다. 상태별 필수 필드는 설계 §5.1 "어댑터" 줄을 따른다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :test --tests '*HttpPaymentGatewayTest' --tests '*GatewayConfigTest'` → PASS

- [ ] **Step 5: 커밋** — `git commit -m "결제사 취소·취소 조회 포트와 HTTP 어댑터"`

---

### Task 6: 취소 API와 TX1·TX2

**Files:**
- Create: `src/main/java/com/paymentlab/payment/application/{CancelCommand,CancelOutcome,CancelPreparation,PreparedCancel,CancelCompletion,CancelService,CancelHooks}.java`
- Modify: `src/main/java/com/paymentlab/payment/application/RecoveryScheduling.java`, `src/main/java/com/paymentlab/recovery/application/RecoveryTaskService.java`, `src/main/java/com/paymentlab/payment/infrastructure/{PaymentRepository,PaymentEntryRepository,PaymentAttemptRepository}.java`, `src/main/java/com/paymentlab/payment/api/{PaymentController,PaymentErrorHandler}.java`, `src/main/java/com/paymentlab/payment/domain/PaymentErrorCode.java`, `src/main/java/com/paymentlab/shared/idempotency/PayloadHasher.java`, `src/test/java/com/paymentlab/support/RecoveryScenarios.java`(`paidPayment()` 도우미)
- Test: `src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java`, `src/test/java/com/paymentlab/payment/api/PaymentApiTest.java`

**Interfaces:**
- Consumes: Task 4 도메인, Task 5 포트
- Produces:
  - `record CancelCommand(String idempotencyKey, long paymentId)`, `record CancelOutcome(PaymentView view, CancelResultKind kind)` — `enum CancelResultKind { CANCELED, IN_PROGRESS, REJECTED }`
  - `CancelService.cancel(CancelCommand) : CancelOutcome` — `@Transactional(propagation = NEVER)`, `PaymentService.pay`와 같은 TX1 → 호출 → TX2 구조와 멱등 충돌 재조회
  - `CancelPreparation.prepare(CancelCommand) : PreparedCancel` — `record PreparedCancel(long paymentId, boolean ownedByCaller, Long cancelAttemptId, CancellationRequest request)`
  - `CancelCompletion.applyResult(long cancelAttemptId, CancelResult result)`
  - `RecoveryScheduling`의 메서드를 유형 인자로 일반화한다: `scheduleInquiry(long attemptId, String taskType, Instant nextRunAt, Instant now)`, `completeInquiry(long attemptId, String taskType, Instant now)`, `scheduleInquiryAfterUnknown(long attemptId, String taskType, Instant nextRunAt, Instant now)`. 기존 승인 호출부는 `RecoveryTask.INQUIRE_AUTHORIZATION`을 넘긴다.
  - `PayloadHasher.hashCancel(long paymentId) : String`
  - `PaymentErrorCode` + `PAYMENT_NOT_CANCELABLE`(409), `CANCEL_NOT_SUPPORTED`(409), `CANCEL_REJECTED`(422)
  - `POST /v1/payments/{id}/cancel`, 헤더 `Idempotency-Key`(필수, 100자 이하), 본문 없음. 응답 본문 `PaymentView`(422는 ProblemDetail)
  - `PaymentRepository.findChannelById(long id) : Optional<Channel>`(스칼라 JPQL `select p.channel from Payment p where p.id = :id`. 엔티티를 영속성 컨텍스트에 올리지 않는다. 계획 리뷰 H-2)
  - `PaymentAttemptRepository.findAuthorizationExtTxIdByLegId(long legId) : Optional<String>`(AUTHORIZE 원장의 Attempt `ext_tx_id`), `PaymentAttemptRepository.maxAttemptNo(long legId, String operation) : int`(없으면 0)
  - 테스트 동기화 지점: `CancelPreparation`이 `findChannelById` 직후 호출하는 `CancelHooks.afterChannelRead(long paymentId)`(기본 빈은 아무것도 하지 않음, 테스트가 교체. 2a Mock `StoreHooks`와 같은 방식)
  - 테스트 지원: `RecoveryScenarios.paidPayment(String orderRef) : long`(PAID 결제 하나 만들고 paymentId 반환), `RecoveryScenarios.authorizationExtTxId(long paymentId) : String`

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// CancelServiceIntegrationTest (RecoveryScenarios 상속)
@Test void cancelPaidPaymentIsCanceled()               // 200 kind CANCELED, Payment·Leg CANCELED, 취소 Attempt SUCCEEDED, CANCEL 원장 1건(amount 80000, sourceRef "CANCEL:A:"로 시작), 작업 INQUIRE_CANCELLATION DONE, Mock cancelCalls 1
@Test void netAmountOfCanceledPaymentIsZero()          // AUTHORIZE 합 − CANCEL 합 = 0
@Test void rejectedCancelRestoresPaid()                // REJECT 예약 → REJECTED, PAID, Leg APPROVED, 취소 Attempt REJECTED, 원장 변화 없음, 작업 DONE
@Test void retryAfterRejectCreatesSecondAttempt()      // 새 키 → attempt_no 2, 성공
@Test void unknownCancelStaysCanceling()               // DELAY_AFTER_SAVE 3000(read timeout 초과) → IN_PROGRESS, 취소 Attempt UNKNOWN, next_check_at = now+5s = 작업 next_run_at, 원장 0
@Test void cancelAmountMismatchStaysCanceling()        // Mock은 금액이 다르면 거절하므로 HTTP로 만들 수 없다: TX1 후 CancelCompletion.applyResult(id, new Canceled("cx", 다른 금액)) 직접 호출 → CANCELING, 취소 Attempt UNKNOWN, 원장 0, WARN 1회(금액·외부 ID 없음). Rejected(다른 금액)도 같은 결과
@Test void tx2FailureLeavesSending()                   // CancelCompletion을 스파이로 예외 주입(2a T04 테스트와 같은 방식) → IN_PROGRESS, 취소 Attempt SENDING, 작업 PENDING
@Test void nonPaidPaymentIsNotCancelable()             // PROCESSING·UNKNOWN·FAILED → PAYMENT_NOT_CANCELABLE, 시도·멱등 행 없음
@Test void cancelingPaymentReturnsInProgressWithoutNewAttempt() // 다른 키 → IN_PROGRESS, 취소 Attempt 1개
@Test void canceledPaymentReturnsCanceledWithoutNewAttempt()
@Test void sameKeyReplaysCurrentState()                // CANCELED → CANCELED, CANCELING → IN_PROGRESS, 거절 후 PAID → REJECTED, Mock cancelCalls 증가 없음
@Test void sameKeyDifferentPaymentIsReused()           // IDEMPOTENCY_KEY_REUSED
@Test void concurrentCancelWhileCallInFlight()         // (L-1) PaymentGateway를 스파이로 감싸 A의 cancel 호출을 CountDownLatch로 보류(실제 호출은 해제 후) → A의 TX1 커밋 확인 → B(다른 키) → B IN_PROGRESS → 래치 해제 → A CANCELED. 취소 Attempt 1개, Mock cancelCalls 1. 시간 지연에 의존하지 않는다
@Test void concurrentCancelAfterHoldIsInProgress()     // (L-1) A: HOLD → A 202 → B(다른 키) 202, Mock cancelCalls 1 → release → runOnce → CANCELED
@Test void staleChannelReadDoesNotHideCanceling()      // (H-2) B를 findChannelById 직후 동기화 지점에서 멈춤 → A TX1 커밋 → B 재개 → B 202, 취소 Attempt 1개, Mock cancelCalls 1. 변형: A가 CANCELED까지 커밋한 뒤 B 재개 → B 200
@Test void cancelAfterOthersRejectionStartsNewAttempt() // A 거절 확정 → B(새 키) 새 시도
@Test void canceledOrderRejectsNewPayment()            // 같은 주문 결제 → ORDER_ALREADY_HAS_ACTIVE_PAYMENT
@Test void sameKeyForPayAndCancelDoesNotCollide()      // 결제 키 "k-1"과 취소 키 "k-1" → 둘 다 정상
@Test void payReplayOfCanceledPaymentIs200()           // 취소 뒤 결제 생성 요청을 같은 키로 재생 → 200, status CANCELED
// PaymentApiTest
@Test void cancelResponseCodes()                       // 200 / 202 / 422(code CANCEL_REJECTED, 거절 코드 없음) / 409(PAYMENT_NOT_CANCELABLE)
@Test void cancelRequiresIdempotencyKey()              // 누락·공백 400, 101자 400
@Test void cancelUnknownPaymentIs404WithoutIdempotencyRow()
@Test void cancelNonNumericIdIs400()
@Test void getShowsCancelingAndCanceled()              // GET 응답의 status·legs[].status
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*CancelServiceIntegrationTest' --tests '*PaymentApiTest'` → FAIL

- [ ] **Step 3: 구현**
  - TX1(READ_COMMITTED): `findChannelById`로 존재와 channel만 확인(없으면 404, 멱등 행 쓰기 전. **`findById` 금지**: 잠금 전에 엔티티가 관리 상태가 되면 이후 `findForUpdateById`가 잠금은 얻어도 그사이 다른 TX가 커밋한 상태를 필드에 반영하지 않을 수 있다. 계획 리뷰 H-2) → 멱등 행 조회(scope = 결제의 `channel`, operation `CANCEL_PAYMENT`, 해시 `hashCancel`) → Payment·Leg 잠금(이 잠금 쿼리가 Payment 엔티티의 최초 로딩이어야 한다) → 상태 판정(설계 §5.3 표) → 승인 extTxId 조회 → 취소 Attempt(attempt_no = max + 1, `merchantRequestId` = UUID) 저장 → `leg.startCancel`, `payment.startCancel` → 작업 `INQUIRE_CANCELLATION`(next_run_at = Attempt leaseUntil) → 멱등 행 저장·flush. CANCELING·CANCELED이면 멱등 행만 저장하고 `ownedByCaller=false`.
  - 같은 키 재생에서 PAID면 `REJECTED`를 돌려준다(설계 §5.3).
  - TX2: 2a `PaymentCompletion`과 같은 잠금·소속·활성 시도 검사. Payment·Leg는 CANCELING이어야 한다. 결과 표는 설계 §5.3을 따른다. 금액 불일치 WARN은 2a `RecoveryApplier.amountMismatch`처럼 커밋 후에 남긴다. 작업 갱신은 `RecoveryScheduling`의 일반화 메서드로 한다(PARKED 처리는 Task 8).
  - 컨트롤러 상태 코드: `CANCELED` → 200, `IN_PROGRESS` → 202, `REJECTED` → `PaymentException(CANCEL_REJECTED)`.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :test` → 전부 PASS

- [ ] **Step 5: 커밋** — `git commit -m "카드 전액 취소 API: 멱등 키, TX1·TX2, 거절·미확정 처리"`

---

### Task 7: 취소 조회 처리기

**Files:**
- Create: `src/main/java/com/paymentlab/recovery/application/{CancellationInquiryHandler,CancellationRecoveryApplier}.java`
- Modify: `src/main/java/com/paymentlab/recovery/application/{RecoveryClaimer,RecoveryWorker,RecoveryAlert}.java`
- Test: `src/test/java/com/paymentlab/recovery/application/CancellationRecoveryTest.java`, `src/test/java/com/paymentlab/recovery/application/RecoveryWorkerTest.java`(알림 문구에 유형 추가 단언)

**Interfaces:**
- Consumes: Task 3 `RecoveryHandler`·`RecoveryGuard`·`ClaimedTask`, Task 4 도메인, Task 5 포트, Task 6 `RecoveryScenarios.paidPayment`
- Produces:
  - `CancellationInquiryHandler implements RecoveryHandler<CancellationInquiryResult>`(taskType `INQUIRE_CANCELLATION`)
  - `RecoveryClaimer`는 operation이 CANCEL이면 `originalExtTxId`를 `findAuthorizationExtTxIdByLegId`로 읽어 담는다(잠금 없음)
  - `RecoveryAlert`에 `taskType` 추가. WARN 문구: 승인 "승인 결과가 장기 미확정입니다", 취소 "취소 결과가 장기 미확정입니다"(나머지 필드는 2a 그대로)

- [ ] **Step 1: 실패하는 테스트 작성** (취소를 UNKNOWN으로 만든 뒤 `runOnce` 직접 호출)

```java
@Test void inquiryCanceledConfirmsCancel()             // CANCELED, CANCEL 원장 1건, 작업 DONE, Mock cancelCalls 1·cancelInquireCalls 1
@Test void inquiryRejectedRestoresPaid()               // DELAY_AFTER_SAVE로 UNKNOWN을 만든 뒤 mockDbConnection으로 그 행을 REJECTED(reject_code TEST_REJECT, 같은 amount)로 갱신 → runOnce → PAID, 취소 Attempt REJECTED, 작업 DONE
@Test void inquiryNotFoundFinalRestoresPaidAsNotSent() // TX1 후 호출 전 중단(PreparedCancel만 만들고 호출 생략), 기한 뒤 → 취소 Attempt NOT_SENT, PAID, 다시 취소 가능
@Test void inquiryBeforeWindowKeepsCanceling()         // NOT_FOUND → CANCELING, retry_count 1, last_outcome NOT_FOUND
@Test void inquiryConflictKeepsCancelingAndWarnsOnce() // CONFLICT 2회 → CANCELING, last_outcome CANCEL_CONFLICT, WARN 1회
@Test void inquiryAmountMismatchKeepsCanceling()      // UNKNOWN 뒤 Mock 행 amount를 SQL로 바꿔 조회 금액 불일치 → CANCELING, AMOUNT_MISMATCH, 원장 0
@Test void inquiryPendingAndFailedKeepCanceling()      // HOLD → PENDING, Mock 중단 → INQUIRY_FAILED
@Test void inquiryUsesOriginalExtTxIdAndRequestedAt()  // Mock에 전달된 쿼리 값이 승인 extTxId·취소 Attempt createdAt
@Test void staleCancelResultIsDiscarded()              // 2a staleWorkerResultIsDiscarded와 같은 구성
@Test void mixedTasksAreEachAppliedOnce()              // 승인·취소 작업이 섞인 집합을 작업자 2개가 동시 실행 → 조회·반영 각 1회, 원장 중복 0
@Test void cancelAlertMentionsCancellation()           // 30분 경과 취소 작업 → "취소 결과가 장기 미확정" WARN 1회
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*CancellationRecoveryTest'` → FAIL

- [ ] **Step 3: 구현** — 반영 표는 설계 §5.5 "취소 조회 반영". 공통 검사는 `RecoveryGuard.discardReason`에 Payment `{CANCELING}`, Leg `{CANCELING}`을 넘긴다. 확정 전이는 Task 6 `CancelCompletion`과 같은 도메인 메서드를 쓴다(공용 메서드로 묶는 것은 구현자 판단).

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :test` → 전부 PASS

- [ ] **Step 5: 커밋** — `git commit -m "취소 조회 처리기: CANCELING 복구와 취소 충돌 경고"`

---

### Task 8: 반영 실패 재예약·격리와 늦은 TX2

**Files:**
- Create: `src/main/java/com/paymentlab/recovery/application/RecoveryFailureRecorder.java`
- Modify: `src/main/java/com/paymentlab/recovery/application/{RecoveryWorker,RecoveryApplier,CancellationRecoveryApplier,RecoveryGuard,RecoveryProperties,RecoveryTaskService}.java`, `src/main/resources/application.yml`(`payment.recovery.max-apply-failures: 3`)
- Test: `src/test/java/com/paymentlab/recovery/application/RecoveryParkingTest.java`, `src/test/java/com/paymentlab/recovery/application/RecoveryWorkerTest.java`(2a 한계 단언 갱신), `src/test/java/com/paymentlab/payment/application/{PaymentServiceIntegrationTest,CancelServiceIntegrationTest}.java`(늦은 TX2)

**Interfaces:**
- Consumes: Task 4 `RecoveryTask.recordApplyFailure`·`completeFromParked`, `ApplyFailure`
- Produces:
  - `RecoveryFailureRecorder.record(ClaimedTask claimed, ApplyFailure failure)` — `@Transactional(propagation = REQUIRES_NEW, isolation = READ_COMMITTED)`, 작업 행만 잠금. PENDING·version·owner가 다르면 아무것도 하지 않는다. 격리되면 커밋 후 WARN "복구 작업을 격리했습니다: taskId, taskType, paymentId, attemptId, lastFailure".
  - 처리기 `apply`가 불변식 위반 폐기 사유를 돌려주도록 `RecoveryHandler.apply` 반환형을 `Optional<ApplyFailure>`로 바꾼다. 폐기는 롤백이 아니므로 작업자가 반영 트랜잭션이 끝난 뒤 기록기를 부른다(설계 §5.6. 같은 기록기로 모은다).
  - `RecoveryProperties` + `@DefaultValue("3") int maxApplyFailures`(1 이상 검증)
  - `RecoveryTaskService.completeInquiry`: 작업이 PENDING이면 `complete`, PARKED면 `completeFromParked`, DONE이면 아무것도 하지 않는다. `scheduleInquiryAfterUnknown`: PENDING이면 기존 동작, PARKED·DONE이면 작업을 바꾸지 않는다.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// RecoveryParkingTest
@Test void rollbackIsRescheduledWithBackoff()          // jitter 1.0. 반영 1회 롤백 → apply_failure_count 1, last_failure APPLY_ROLLBACK, next_run_at = now+5s(15초 아님, M-3), lease null, retry_count 불변. 2회 → now+15s
@Test void threeRollbacksPark()                        // 시계를 백오프만큼 옮기며 3회(5초 → 15초 → PARKED) → PARKED, parked_at, WARN 1회, 이후 runOnce가 선점 0
@Test void higherLimitUsesCappedBackoff()              // max-apply-failures 6: 간격 5초 → 15초 → 60초 → 300초 → 300초 → PARKED (M-3)
@Test void parkedTaskDoesNotBlockOthers()              // A PARKED, B 정상 → B PAID
@Test void invariantViolationCountsAsFailure()         // 작업 PENDING인데 Attempt를 SQL로 SUCCEEDED로 주입 → ATTEMPT_RESOLVED 3회 뒤 PARKED, 원장·결제 불변
@Test void operationMismatchAtApplyIsRecorded()        // (M-2) 조회 뒤 반영 직전에 Attempt operation만 SQL로 바꾸고 선점 version·owner 유지 → 결과 미적용(상태·원장 불변), TASK_OPERATION_MISMATCH 기록
    // (Task 7 리뷰 M-1 이월) 기존 originalExtTxIdMismatchDiscardsCancellationResult에 단언 추가: 반영 직전 승인 Attempt ext_tx_id만 SQL로 변경 → 결과 미적용, REQUEST_MISMATCH가 실패 기록기에 기록(apply_failure_count 1, last_failure REQUEST_MISMATCH), 로그에 거래 ID 없음
@Test void operationMismatchSkipsInquiry()             // 승인 Attempt에 INQUIRE_CANCELLATION 작업 주입 → Mock 조회 0회, TASK_OPERATION_MISMATCH, 3회 뒤 PARKED
@Test void unknownTaskTypeCountsAsFailure()            // task_type 'BOGUS' 주입 → UNKNOWN_TASK_TYPE
    // (Task 3 리뷰 L-2 이월) 한 실행에서 2건 이상 처리하도록 설정하고, 먼저 선점될 작업 A만 task_type 'BOGUS', 뒤에 정상 승인 작업 B를 둔다.
    //   A: Mock 조회 0회, Payment·Leg·Attempt·원장 불변, UNKNOWN_TASK_TYPE 기록·백오프 재예약, 상한 도달 시 PARKED
    //   같은 실행에서 A를 다시 선점하지 않고 B는 정상 조회·반영(조회 횟수는 요청 ID별로 확인)
    //   Task 3의 임시 동작(ERROR 로그 후 작업 그대로 둠)을 고정하는 단언은 두지 않는다
@Test void inquiryExceptionCountsAsFailure()           // 처리기 조회가 RuntimeException → INQUIRY_EXCEPTION
@Test void normalRaceIsNotFailure()                    // 선점 후 TX2가 먼저 확정 → apply_failure_count 0
@Test void gatewayUnresolvedIsNeverParked()            // Mock 조회 실패 10회 → PENDING, retry_count 10, apply_failure_count 0
@Test void failureCountResetsOnCommittedApply()        // 실패 2회 → NOT_FOUND 재예약 커밋 → 실패 1회 → count 1, PENDING
@Test void recorderAfterTx2DoesNothing()               // 기록기 직전 TX2 확정 커밋(동기화 지점) → DONE 유지, WARN 없음
@Test void approvalParkedStateKeepsProcessingSending() // TX2 누락 + 롤백 3회 → Payment·Leg PROCESSING, Attempt SENDING, 작업만 PARKED
@Test void singleTaskPerRunIsFairAfterFailure()        // max-tasks-per-run=1, A 롤백 계속, B 정상 → 두 번째 실행에서 B 처리
// PaymentServiceIntegrationTest / CancelServiceIntegrationTest
@Test void lateTx2SuccessCompletesParkedTask()         // 승인·취소 각각: 작업 PARKED 후 TX2 성공 → 확정, 원장 1건, 작업 DONE, parked_at 유지, count 0, 응답 201/200
@Test void lateTx2UnknownKeepsParked()                 // 승인·취소 각각: Attempt UNKNOWN·next_check_at 설정, 작업 PARKED·next_run_at 불변, 202
```

- [ ] **Step 2: 2a 한계 단언 갱신** — `RecoveryWorkerTest.alertIsLoggedOnceEvenWhenApplyKeepsRollingBack`(반복 롤백 중 시계 이동 간격과 재선점 기대를 재예약 백오프에 맞춘다. 알림 1회·`alerted_at` 유지 단언은 그대로), `expiredFailedTaskDoesNotStarveOtherDueTasks`(재예약 뒤에도 B가 처리됨을 단언)를 새 동작에 맞게 고친다. 다른 2a 단언은 바꾸지 않는다. 고친 테스트와 이유를 Task 리뷰 기록에 남긴다(설계 §5.5 "2a 동작이 바뀌는 범위").

- [ ] **Step 3: 실패 확인** — Run: `./gradlew :test --tests '*RecoveryParkingTest' --tests '*RecoveryWorkerTest' --tests '*PaymentServiceIntegrationTest' --tests '*CancelServiceIntegrationTest'` → 새 테스트 FAIL

- [ ] **Step 4: 구현** — 유형·operation 허용 조합은 `INQUIRE_AUTHORIZATION` ↔ `AUTHORIZE`, `INQUIRE_CANCELLATION` ↔ `CANCEL`뿐이다. 반영 단계의 `RecoveryGuard`는 version·owner 검사 **뒤에** 잠근 작업의 `task_type`과 잠근 Attempt의 `operation`을 선점 값과 각각 대조하고, 다르면 `TASK_OPERATION_MISMATCH`를 돌려준다(계획 리뷰 M-2. version·owner 변경은 정상 경합이라 먼저 걸러지며 실패로 세지 않는다). `RecoveryWorker.process`: operation 일치 확인(조회 전) → 처리기 조회(예외면 `INQUIRY_EXCEPTION`) → 반영(예외면 `APPLY_ROLLBACK`, 폐기 사유면 그 값) → 실패면 기록기. 기록기 실패는 ERROR 로그만(2a 동작으로 떨어진다). `RecoveryGuard`는 폐기 사유를 `ApplyFailure` 또는 정상 경합(`VERSION_CHANGED`, `OWNER_CHANGED`, `TASK_NOT_PENDING`)으로 구분해 돌려준다.

- [ ] **Step 5: 통과 확인** — Run: `./gradlew :test` → 전부 PASS

- [ ] **Step 6: 커밋** — `git commit -m "반영 실패 재예약과 PARKED 격리, 격리 작업에 늦게 도착한 TX2 처리"`

---

### Task 9: 운영 API

**Files:**
- Create: `src/main/java/com/paymentlab/ops/api/{OpsRecoveryTaskController,OpsAuthInterceptor,OpsWebConfig,OpsErrorHandler}.java`, `src/main/java/com/paymentlab/ops/application/{OpsProperties,OpsRecoveryTaskService,RecoveryTaskView,RecoveryTaskFilter}.java`, `src/main/java/com/paymentlab/ops/domain/OpsAuditLog.java`, `src/main/java/com/paymentlab/ops/infrastructure/OpsAuditLogRepository.java`
- Modify: `src/main/java/com/paymentlab/recovery/infrastructure/RecoveryTaskRepository.java`(`JpaSpecificationExecutor<RecoveryTask>`), `src/main/resources/application.yml`(`payment.ops.token: ${PAYMENT_OPS_TOKEN:}`), `src/test/java/com/paymentlab/support/IntegrationTest.java`(테스트 토큰 등록)
- Test: `src/test/java/com/paymentlab/ops/api/OpsRecoveryTaskApiTest.java`

**Interfaces:**
- Consumes: Task 4 `RecoveryTask.retryNow`, `ops_audit_log`
- Produces:
  - `GET /v1/ops/recovery-tasks?state=&type=&outcome=&from=&to=&page=&size=` → 200 `{"items":[RecoveryTaskView...],"page","size","totalElements"}`. `state`는 반복 가능. 정렬 `next_run_at, id`. `size` 기본 20, 1~100.
  - `record RecoveryTaskView(long taskId, String taskType, String state, long paymentId, long attemptId, int retryCount, int applyFailureCount, String lastOutcome, String lastFailure, Instant nextRunAt, Instant leaseUntil, Instant alertedAt, Instant parkedAt, Instant createdAt, Instant updatedAt)`
  - `POST /v1/ops/recovery-tasks/{id}/retry` → 200 `RecoveryTaskView`, 409 `TASK_IN_PROGRESS`·`TASK_DONE`, 404 `TASK_NOT_FOUND`. 작업이 실제로 바뀐 경우에만 같은 트랜잭션에서 `ops_audit_log`(action `RETRY_RECOVERY_TASK`, target_type `RECOVERY_TASK`)를 1행 쓴다(설계 §5.7 유지, 계획 리뷰 L-2). PENDING이고 `next_run_at`이 이미 `now`와 같으면 아무것도 바꾸지 않고(version 불변) 감사 로그도 쓰지 않으며 200을 돌려준다. `RecoveryTask.retryNow`는 변경 여부를 알 수 있게 `RetryResult(RecoveryTaskState before, boolean changed)`를 돌려준다(Task 4 시그니처를 이에 맞춘다).
  - 인증: `OpsAuthInterceptor`가 `/v1/ops/**`에 적용된다. `X-Ops-Token`을 `MessageDigest.isEqual`로 비교한다(공백 제거 없음). `X-Operator-Id`는 `^[A-Za-z0-9_-]{1,64}$`. 토큰 설정이 비어 있으면 모든 요청 401. 오류 본문은 ProblemDetail `code` `OPS_UNAUTHORIZED`.
  - `OpsErrorHandler`는 ops 컨트롤러에만 적용되고, 잘못된 파라미터는 400 `INVALID_REQUEST`.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
@Test void listFiltersByStateTypeOutcomeAndDate()      // 승인·취소·PARKED·DONE 작업 혼합 → 각 필터 결과 ID 집합, 정렬 순서
@Test void listPaginates()                             // size 2, page 0·1, totalElements
@Test void listHidesAmountsAndExternalIds()            // 응답 JSON에 amount·extTxId·merchantRequestId 키 없음
@Test void invalidFiltersAre400()                      // state=BOGUS, size=0·101, from>to, from=abc
@Test void retryParkedTaskResumes()                    // PARKED → 200 PENDING·count 0·parkedAt null, 감사 로그 1행(operator, before PARKED, after PENDING), 다음 runOnce가 처리
@Test void retryPendingMovesNextRunAt()                // 미래 next_run_at → now
@Test void retryLeasedIs409()                          // TASK_IN_PROGRESS, 감사 로그 없음
@Test void retryDoneIs409AndMissingIs404()
@Test void retryAuditFailureRollsBackTaskChange()      // 감사 로그 저장 예외 주입 → 작업 PARKED 유지, 감사 로그 0
@Test void repeatedRetryAtSameInstantWritesOneAuditRow() // (L-2) 고정 시계에서 PARKED 작업 두 번 호출 → 둘 다 200, 작업 수 불변, 감사 로그 1행, 두 번째 호출 전후 version 동일
@Test void repeatedRetryAfterClockAdvanceWritesAuditRow() // (L-2) 미래 next_run_at인 PENDING 작업에 호출 → 시계 전진 → 다시 호출 → 감사 로그 2행, version 2 증가
@Test void missingOrWrongTokenIs401()
@Test void tokenWithWhitespaceIs401()
@Test void malformedOperatorIdIs401()                  // 누락, 65자, 공백, "a/b"
@Test void emptyConfiguredTokenDisablesOps()           // 별도 컨텍스트(token 빈 값) → 올바른 듯한 헤더도 401
@Test void tokenIsNotLogged()                          // CapturedOutput에 토큰 문자열 없음
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*OpsRecoveryTaskApiTest'` → FAIL

- [ ] **Step 3: 구현** — 재시도는 작업 행만 잠그고(`findForUpdateById`), `retryNow`의 예외를 409로 바꾼다. 목록은 Specification으로 조건을 조합한다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew :test` → 전부 PASS

- [ ] **Step 5: 커밋** — `git commit -m "운영 API: 복구 작업 조회·재시도, 운영 토큰 인증, 감사 로그"`

---

### Task 10: 인수 테스트 T08a와 문서

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/CancelAcceptanceTest.java`
- Modify: `docs/spec/decisions.md`("Phase 2b 취소 결정" 절, 응답 코드 표, 사유 표), `README.md`(취소 API, 운영 API와 토큰 설정, 격리 작업 점검 절차, `HOLD`·장애 주입은 테스트 전용임)

**Interfaces:**
- Consumes: Task 1~9 전체

- [ ] **Step 1: 인수 테스트 작성** (HTTP로 결제·취소 API 호출, 작업자는 `runOnce` 직접 호출, 시계는 `TestTime`)

```java
@Test void t08aCancelResponseLost()                    // DELAY_AFTER_SAVE 3000 → 202 CANCELING, 원장 CANCEL 0 → runOnce → GET CANCELED, CANCEL 원장 1, cancelCalls 1, cancelInquireCalls 1
@Test void cancelTx2FailureRecoveredAfterLease()       // TX2 예외 → 202, 취소 Attempt SENDING → lease 뒤 runOnce → CANCELED, cancelCalls 1
@Test void cancelNeverSentIsConfirmedNotProcessed()    // TX1 후 중단 → 기한 전 CANCELING, 기한 뒤 PAID·NOT_SENT → 새 키 취소 → CANCELED. 기한 지난 원 요청 POST는 취소되지 않음
@Test void conflictNeverReturnsToPaid()                // 원거래를 Mock에서 다른 id로 먼저 취소 → 앱 취소 202 → 기한 뒤 runOnce 여러 번 → CANCELING 유지, CONFLICT
@Test void conflictWithNeverSentRequest()              // 위 상태에서 TX1 후 중단 → 기한 뒤 CONFLICT(H-1)
@Test void parkedTaskRecoveredByOperatorRetry()        // 반영 롤백 3회 → PARKED → 원인 제거 → 운영 retry → runOnce → CANCELED
```

- [ ] **Step 2: 실행** — Run: `./gradlew :test --tests '*CancelAcceptanceTest'` → PASS(실패하면 해당 Task로 돌아가 고친다)

- [ ] **Step 3: 문서** — `decisions.md`에 설계 §8 목록을 옮기고, 응답 코드 표의 "취소" 행을 설계 §5.3 표로 바꾼다. README에 격리 작업 점검(PARKED 조회 → 원인 확인 → retry)과 `CONFLICT` 건의 운영자 대조 절차를 적는다.

- [ ] **Step 4: 전체 검증** — Run: `./gradlew --offline clean build` → BUILD SUCCESSFUL, 실패 0. Run: `git diff --check` → 출력 없음. 인수·동시성 테스트(`*AcceptanceTest`, `*ConcurrencyAcceptanceTest`, `CancellationRecoveryTest.mixedTasksAreEachAppliedOnce`)를 5회 반복 실행해 모두 PASS

- [ ] **Step 5: 커밋** — `git commit -m "T08a 취소 응답 유실 인수 테스트와 Phase 2b 결정·운영 문서"`
