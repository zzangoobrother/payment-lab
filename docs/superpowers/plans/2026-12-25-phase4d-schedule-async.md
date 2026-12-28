# Phase 4d 일별 체인 스케줄·비동기 실행·청구 작업 중단·원천 파일 재검증·실행 소유 응답 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 영업일이 끝나면 스케줄이 README의 일별 순서(①\~⑥)를 사람 없이 실행하고 밀린 날을 따라잡게 하며, 4a\~4c가 넘긴 막힌 상태(무응답 결제사, 중단·거부된 원천 파일, 실행 소유를 잃은 작업의 500, 동기 실행)를 풀 수단을 만든다.

**Architecture:** 스케줄의 주기(`DailyChainWorker.runOnce`)는 끝나지 않은 영업일마다 데이터의 사실(청구 상태, 적재된 파일, 내려받은 시각, 마감 선행 조건, 후보 평가)에서 빠진 단계를 유도해(`ChainFactsReader` → `ChainRules` → `DayPlanner`) 기존 작업 클래스를 그대로 부른다. 저장하는 것은 영업일당 한 행(`settlement_schedule_day`)과 주기 lease 한 행뿐이다. 비동기 실행은 기존 실행기(`SettlementJobRunner`)의 시작 트랜잭션을 요청 스레드에서 하고 본문만 크기가 정해진 실행기로 넘긴다. 재검증은 기존 적재기(`SourceFileImporter`)의 파싱·청크 적재를 다시 쓰는 `IMPORT_*` 실행 하나다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Spring Data JPA(Hibernate 7, `ddl-auto: validate`), `JdbcTemplate`, Testcontainers, JUnit 5, AssertJ, Mockito 스파이(`@MockitoSpyBean`), MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-25-phase4d-schedule-async-design.md`(이하 "설계", 커밋 `4bc1eaa`). 앞 단계는 4a 설계(`2026-12-23-phase4a-reconciliation-design.md`), 4b 설계(`2026-12-25-phase4b-payout-deposit-design.md`), 4c 설계(`2026-12-25-phase4c-settlement-close-design.md`)다. 각 Task는 표시한 절을 함께 읽는다. 이 설계서는 Codex 리뷰 3회에서 PASS를 받지 못했다. 3회차 지적 네 건의 수정(§5.3 "후보 평가와 미완료 회차", "이어 가기는 그 회차만 이어 간다", §5.6 실패 상세의 선완료 문구, §6 공통 검사)은 다시 검증받지 않았으므로 Task 6·7은 그 절을 코드와 특히 대조한다. 구현 중 설계와 코드가 어긋나거나 설계가 판정을 정하지 않은 경우를 만나면 추측하지 말고 Task를 멈추고 보고한다.

## Global Constraints

- 4a 계획(`docs/superpowers/plans/2026-12-24-phase4a-reconciliation.md`), 4b 계획(`2026-12-25-phase4b-payout-deposit.md`), 4c 계획(`2026-12-25-phase4c-settlement-close.md`)의 Global Constraints를 그대로 따른다(한국어 주석·커밋, 패키지 의존(`SettlementDependencyTest`), settlement는 결제·포인트 테이블에 쓰지 않음, 외부 호출 중 트랜잭션 금지, `RunGuard.requireOwned`·`saveProgress`, UTC `DATETIME(6)`, 고정 sleep 금지, `./gradlew --offline`, 훅 빈 방식, 로그 금지 항목, 미해결은 `WAITING`·`OPEN`). 아래는 4d가 바꾸거나 더하는 것이다.
- Mock은 바꾸지 않는다. Mock의 매입 접수 장애 `DROP`은 접수하고 `ACCEPTED`를 돌려주며, `DELAY_RESPONSE`는 처음 접수할 때만 늦는다(`mock-gateway/.../AcquisitionStore.java`). "응답하지 않는다", "접수하지 않는다", "접수하고도 응답을 계속 잃는다"는 `@MockitoSpyBean SettlementGateway`로 만든다(Task 2의 `TestGatewayFaults`).
- 스케줄이 실행한 작업의 실행자는 `JobRequest.SCHEDULER`(`"system:scheduler"`)다. 운영자 ID의 형식(`[A-Za-z0-9_-]{1,64}`)은 바꾸지 않는다.
- **체인의 판정은 읽기이고 사실만 본다.** `failure_code`·`failure_detail`·작업의 반환값·예외로 단계의 끝남·막힘을 정하지 않는다(설계 5.3). 예외는 "바쁨"과 "주기를 끝낼지"를 가리는 데만 쓴다.
- **잠금 순서**는 4c와 같다. 새 규칙: 실행기의 시작 확인(`startCheck`, Task 4)은 시작 트랜잭션 안에서 작업 시작 잠금과 배타 검사 뒤에 돈다. 주기 lease와 영업일 행을 쓰는 트랜잭션은 짧고, 다른 settlement 행을 잠그지 않으며, 작업 실행을 감싸지 않는다(`DailyChainWorker.runOnce`는 `Propagation.NEVER`).
- **원천 레코드를 지우는 곳**은 재검증이 `LOADING` 파일을 `REJECTED`로 바꾸는 트랜잭션 한 곳뿐이다(Task 4). `LOADED` 파일의 레코드, 원본 바이트(`content`), `content_hash`는 어떤 경로로도 바뀌지 않는다.
- **응답 코드**(전부 `OpsErrorCode`·`OpsProblems`에 더한다): 409 `SETTLEMENT_RUN_LOST`·`SOURCE_FILE_ALREADY_LOADED`, 404 `SETTLEMENT_JOB_RUN_NOT_FOUND`·`SOURCE_FILE_NOT_FOUND`·`SCHEDULE_DAY_NOT_FOUND`, 502 `SETTLEMENT_PROVIDER_UNRESPONSIVE`, 503 `SETTLEMENT_ASYNC_BUSY`. 비동기 요청의 성공은 202다.
- **운영 감사 로그**: 재검증만 더한다. `action = REVALIDATE_SOURCE_FILE`, `target_type = IMPORT_FILE`, `target_id` = 파일 ID, 상태는 그 실행이 본 재검증 전 상태 → 그 실행이 만든 뒤 상태(`REJECTED` → `LOADED`, `LOADING` → `REJECTED`, `REJECTED` → `REJECTED` 등). 재검증이 대상 파일을 판정했으면 성공이든 거부든 한 건을 남긴다(상태가 같아도 남긴다). 대상을 건드리지 않고 끝난 경우(404, 409, 선완료 거부)에는 남기지 않는다. 전후 상태는 실행이 돌려준 값을 쓰고 `ops`가 파일을 다시 읽어 구하지 않는다(그 사이 다른 실행이 바꿨을 수 있다). `ops`가 실행이 끝난 뒤 자기 트랜잭션으로 쓴다. 작업 실행은 지금처럼 `settlement_job_run`이 기록이다.
- **설정**(잘못된 값은 기동 실패. 기본값은 설계 5.10):

  | 키 | 기본 | 검증 |
  |---|---|---|
  | `settlement.submit.halt-after-unresponsive` | `5` | 1 이상 |
  | `settlement.job.async-threads` | `2` | 1 이상 |
  | `settlement.schedule.enabled` | `false` | — |
  | `settlement.schedule.start-date` | 없음 | `enabled`면 필수 |
  | `settlement.schedule.poll-interval` | `1m` | 양수 |
  | `settlement.schedule.start-delay` | `10m` | 0 이상 |
  | `settlement.schedule.submit-wait` | `24h` | `start-delay`보다 길고 `lookback-days`일 이하 |
  | `settlement.schedule.lookback-days` | `7` | 1 이상 |
  | `settlement.schedule.retry-min` / `retry-max` | `1m` / `1h` | 양수, `retry-min ≤ retry-max` |
  | `settlement.schedule.lease` | `10m` | 양수 |

- **테스트에서의 스케줄**: `enabled`는 기본이 꺼짐이라 `IntegrationTest`를 고치지 않아도 배경 주기가 돌지 않는다. 테스트는 `DailyChainWorker.runOnce(owner)`를 직접 부르고 시각은 `TestTime`으로 옮긴다. 설정이 다른 시나리오는 Spring 컨텍스트를 늘리지 않도록 `withSchedule(...)`(Task 6·7)로 만든 인스턴스를 쓴다.
- **4a\~4c 테스트 수정 원칙**(설계 6장 "4a\~4c 회귀"): 허용하는 수정은 (1) 운영 API에서 `RunLostException`의 500을 기대하던 것, (2) 연속 무응답이 5건 이상인 채 ①의 성공을 기대하던 것, (3) 미확정 청구가 ID 순으로 다시 전송된다고 기대하던 것, (4) 실행 기록 응답의 필드 목록을 통째로 비교하던 것, (5) 이 계획이 이름을 적은 시그니처 변경의 호출부와 이 계획이 이름을 적은 기존 테스트의 기대값이다. 그 밖의 기존 테스트가 깨지면 고치지 말고 멈추고 보고한다. 고친 테스트의 이름을 커밋 메시지 본문에 남긴다(Task 8이 결정 기록에 모은다).
- 각 Task가 끝날 때 `./gradlew --offline :test` 전체가 통과해야 한다. 앱 `:test`는 mock-gateway를 입력으로 잡지 않으므로 Task 8의 마지막 확인은 `./gradlew --offline :mock-gateway:test --rerun :test --rerun`이고, 결과는 `build/test-results/test/*.xml`의 합계로 확인한다.

## Review Focus

1. `GET /job-runs?triggeredBy=`에 `system:scheduler`(`:` 포함), 빈 값, 65자 → 앞은 스케줄의 실행만 돌려주고 뒤 둘은 400. `X-Operator-Id: system:scheduler`로 온 요청은 지금처럼 401이라 사람이 스케줄을 사칭할 수 없다. → Task 1 `jobRunFilterAcceptsSchedulerTriggerAndRejectsMalformed`, `operatorCannotImpersonateScheduler`.
2. `POST /jobs`의 `async`가 `"true"`(문자열), `1`, `"yes"` → 400이고 실행 기록 0건. `null`과 생략은 동기다. → Task 5 `asyncFlagMustBeBooleanOrAbsent`.
3. `POST /source-files/{id}/revalidate`의 id가 `0`, `-1`, `abc`, `9223372036854775808` → 404·404·400·400이고 500이 아니다. 실행 기록과 감사 로그가 늘지 않는다. → Task 4 `revalidateWithBadIdsIsClientError`.
4. 영업일 경계: 영업 시간대 자정에서 `start-delay`가 지나기 1마이크로초 전에는 행을 열지 않고 정확히 지난 순간에는 연다. ①의 기한도 정확히 그 시각부터 넘어감이다. `GET /schedule/days`의 `from > to`, `2026-13-01`, 빈 `status` → 400. → Task 6 `submitDeadlineIsExclusiveAtTheExactInstant`, `scheduleDayQueriesRejectMalformedParameters`, Task 7 `dayRowOpensExactlyAtEndPlusStartDelay`.
5. 주기 도중 예기치 못한 예외(판정 쿼리 실패)가 나도 주기 lease가 풀려 다음 주기가 돈다. 원장이 한 결제사에만 있거나 하나도 없는 영업일도 ⑤⑥까지 가서 끝난다. → Task 7 `tickReleasesLeaseAfterUnexpectedFailure`, `dayWithLedgerOnOnlyOneProviderStillReconcilesAndFinishes`, `providerWithoutLedgerEntriesStillSubmitsOnceAndLoadsEmptyFiles`.

---

### Task 1: V12, 실패 코드와 실패 상세, 실행 기록 조회 (설계 §5.2, §5.6 "실패 코드"·"실패 상세"·"죽은 실행의 표시", §5.9 `job-runs`, §6 AS-7·AS-8)

**Files:**
- Create: `src/main/resources/db/migration/V12__schedule_async.sql`, `settlement/application/RunFailureCode.java`, `FailureNote.java`, `RunFailures.java`
- Modify: `settlement/application/RunContext.java`, `SettlementJobRunner.java`, `SettlementSourceUnavailableException.java`, `settlement/domain/SettlementJobRun.java`, `settlement/infrastructure/SettlementJobRunRepository.java`, `settlement/batch/ImportSourceFileJob.java`, `shared/logging/SqlFailureSummary.java`(제약 이름 표), `ops/application/OpsSettlementService.java`, `SettlementJobRunView.java`, `OpsErrorCode.java`, `ops/api/OpsSettlementController.java`, `OpsProblems.java`, `src/test/java/com/paymentlab/support/IntegrationTest.java`
- Test: `settlement/infrastructure/SettlementMigrationTest.java`, `SettlementSchemaTest.java`, `settlement/application/SettlementJobRunnerTest.java`, `settlement/batch/ImportSourceFileJobTest.java`, `ops/api/OpsSettlementApiTest.java`

(경로의 `settlement/…`, `ops/…`, `shared/…`는 `src/main/java/com/paymentlab/` 아래, 테스트는 `src/test/java/com/paymentlab/` 아래다. 이하 같다.)

**Interfaces:**
- Produces:
  - V12. `bin`은 `CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`의 줄임이다.

    ```sql
    ALTER TABLE settlement_job_run
        ADD COLUMN failure_code VARCHAR(64) NULL,
        ADD COLUMN failure_detail VARCHAR(255) NULL,
        ADD CONSTRAINT chk_settlement_job_run_failure
            CHECK (status = 'FAILED' OR (failure_code IS NULL AND failure_detail IS NULL));
    ALTER TABLE import_file ADD COLUMN downloaded_at DATETIME(6) NULL;
    CREATE TABLE settlement_schedule_day (
        business_date DATE NOT NULL, status VARCHAR(16) NOT NULL, attempts INT NOT NULL,
        next_attempt_at DATETIME(6) NOT NULL, last_attempt_at DATETIME(6) NULL, last_detail VARCHAR(1000) NULL,
        opened_at DATETIME(6) NOT NULL, finished_at DATETIME(6) NULL,
        PRIMARY KEY (business_date),
        CONSTRAINT chk_settlement_schedule_day_status CHECK (status IN ('OPEN', 'DONE', 'EXPIRED')),
        CONSTRAINT chk_settlement_schedule_day_attempts CHECK (attempts >= 0),
        INDEX idx_settlement_schedule_day_due (status, next_attempt_at)
    );
    CREATE TABLE settlement_schedule_state (
        id TINYINT NOT NULL, lease_owner VARCHAR(64) bin NULL, lease_until DATETIME(6) NULL,
        resume_settlement_run_id BIGINT NULL, resume_attempts INT NOT NULL, resume_next_at DATETIME(6) NULL,
        PRIMARY KEY (id), CONSTRAINT chk_settlement_schedule_state_id CHECK (id = 1)
    );
    INSERT INTO settlement_schedule_state (id, resume_attempts) VALUES (1, 0);
    ```

  - `RunFailureCode`: `SETTLEMENT_SOURCE_UNAVAILABLE`, `SOURCE_FILE_REJECTED`, `SETTLEMENT_PROVIDER_UNRESPONSIVE`, `SETTLEMENT_CLOSE_NOT_READY`, `INTERNAL_ERROR`. `static RunFailureCode of(Throwable cause)`: `SettlementSourceUnavailableException` → 첫째, `SourceFileRejectedException` → 둘째, `SettlementCloseNotReadyException` → 넷째, 그 밖 → `INTERNAL_ERROR`(셋째는 Task 2가 더한다). `boolean hasDetail()`은 앞의 둘만 참이다.
  - `FailureNote(LocalDate businessDate, String reason, Long importFileId, Phase phase)`, `enum Phase { LOAD, PRECOMPLETION, REVALIDATION }`. `String text()` = `date=2026-12-23 reason=MERCHANT_MISMATCH file=12 phase=PRECOMPLETION`(`file`은 ID가 있을 때만, `phase`는 `LOAD`가 아닐 때만). `reason`이 `[A-Z0-9_]{1,40}`에 맞지 않으면 `OTHER`로 적는다. 필드 순서는 늘 `date`, `reason`, `file`, `phase`다. `businessDate`는 **실패한 그 파일의** 영업일이다(작업의 영업일이 아니다).
  - `RunFailures`(스레드에 안전): `void add(FailureNote note)`, `String detail()`(노트를 더한 순서대로 `;`로 잇고, 255자를 넘기는 노트부터 버린다. 없으면 null).
  - `RunContext(long runId, JobRequest request, RunCounters counters, RunFailures failures)`. 세 인자 생성자를 남겨 빈 `RunFailures`를 채운다.
  - `SettlementJobRun.fail(Instant now, RunFailureCode code, String detail)`(기존 `fail(Instant)`를 대체), 접근자 `failureCode()`(String), `failureDetail()`, `leaseUntil()`.
  - `SettlementJobRunner.markFailed`: `RunFailureCode.of(cause)`와, `hasDetail()`일 때만 `context.failures().detail()`을 적는다. 예외 메시지는 어디에도 적지 않는다.
  - `SettlementSourceUnavailableException`: 접근자 `businessDate()`, `reason()`.
  - `ImportSourceFileJob.run`·`upload`: 실패를 잡는 자리에서 `run.failures().add(new FailureNote(date, 사유 이름, null, Phase.LOAD))`. 두 영업일이 모두 실패하면 노트가 둘이다(던지는 예외는 지금처럼 먼저 만난 것).
  - `SettlementJobRunView`의 맨 끝에 `String failureCode, String failureDetail, boolean leaseExpired`. `leaseExpired` = 상태가 `RUNNING`이고 `leaseUntil ≤ 지금`.
  - `SettlementJobRunRepository.search(JobType, LocalDate, JobRunStatus, String triggeredBy, Pageable)`(null이면 조건 없음).
  - `OpsSettlementService.jobRuns(String jobType, String businessDate, String status, String triggeredBy, int page, int size)`(`triggeredBy`는 생략하거나 1~64자), `jobRun(long id) -> SettlementJobRunView`(없으면 `OpsException(SETTLEMENT_JOB_RUN_NOT_FOUND)`).
  - 운영 API: `GET /job-runs`에 `triggeredBy`, `GET /job-runs/{id}`(200 / 404 `SETTLEMENT_JOB_RUN_NOT_FOUND`).
  - `IntegrationTest`: `settlement_schedule_day`를 비우고 `settlement_schedule_state`를 `lease_owner = NULL, lease_until = NULL, resume_settlement_run_id = NULL, resume_attempts = 0, resume_next_at = NULL`로 되돌린다.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementMigrationTest — V11까지 올린 스키마에 행을 넣고 V12를 적용한다
@Test void v12KeepsExistingRunsAndFilesAndSeedsScheduleState() { /* FAILED·SUCCEEDED 실행 행과 LOADED·REJECTED 파일 행 → failure_code·failure_detail·downloaded_at 모두 NULL, 행 수 그대로. settlement_schedule_state 1행(id 1, resume_attempts 0), settlement_schedule_day 0행 */ }
// SettlementSchemaTest
@Test void failureColumnsAreAllowedOnlyOnFailedRuns() { /* SUCCEEDED 행에 failure_code를 넣으면 chk_settlement_job_run_failure */ }
@Test void scheduleStateAllowsOnlyTheSingleRow() { /* id 2 삽입은 chk_settlement_schedule_state_id */ }
// SettlementJobRunnerTest
@Test void failedRunRecordsCodeByExceptionType() { /* AS-7: 미수신 → SETTLEMENT_SOURCE_UNAVAILABLE, 거부 → SOURCE_FILE_REJECTED, 마감 선행 조건 → SETTLEMENT_CLOSE_NOT_READY, IllegalStateException → INTERNAL_ERROR */ }
@Test void succeededAndAbandonedRunsHaveNoFailureCode() {}
@Test void failureDetailIsWrittenOnlyForFileCodesAndNeverHoldsTheExceptionMessage() { /* INTERNAL_ERROR는 노트가 있어도 detail NULL. 예외 메시지에 넣은 표식 문자열이 실행 행 어디에도 없다 */ }
// FailureNote는 순수 코드다 — 같은 클래스에 둔다
@Test void failureNoteTextOmitsAbsentFileAndLoadPhaseAndSanitizesReason() { /* "date=2026-12-23 reason=TOO_LARGE", reason "x y" → OTHER */ }
@Test void failureDetailDropsNotesThatWouldExceed255Chars() {}
// ImportSourceFileJobTest — settlementGateway 스파이로 날짜별 결과를 정한다
@Test void bothFailedDatesAreNotedWhileTheFirstFailureDecidesTheCode() { /* AS-7': D−1 미수신·D 거부 → code SETTLEMENT_SOURCE_UNAVAILABLE, detail에 두 노트(날짜와 사유 이름). 반대 순서(D−1 거부·D 미수신)는 code SOURCE_FILE_REJECTED */ }
@Test void tooLargeDownloadNotesReasonWithoutFile() { /* AS-7': TooLarge → "reason=TOO_LARGE", file 없음, import_file 0행 */ }
// OpsSettlementApiTest
@Test void jobRunViewShowsFailureCodeDetailAndLeaseExpiry() { /* AS-8: RUNNING 행을 SQL로 만들고 lease 뒤로 시계를 옮긴다 → GET /job-runs/{id}가 RUNNING·leaseExpired true, 행은 그대로(lease_until·status). 아무 작업이나 시작한 뒤 다시 조회 → ABANDONED·leaseExpired false */ }
@Test void jobRunLookupOfUnknownIdIs404() { /* 0, 없는 ID → 404 SETTLEMENT_JOB_RUN_NOT_FOUND. abc → 400 */ }
@Test void jobRunFilterAcceptsSchedulerTriggerAndRejectsMalformed() { /* triggered_by가 system:scheduler인 행과 ops인 행 → triggeredBy=system:scheduler는 앞의 것만. 빈 값·65자는 400 */ }
@Test void operatorCannotImpersonateScheduler() { /* X-Operator-Id: system:scheduler → 401, 실행 기록 0건 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementMigrationTest' --tests '*SettlementJobRunnerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `SettlementMigrationTest`는 기존 V10·V11 테스트와 같은 방식(대상 버전까지 올린 뒤 행을 넣고 다음 버전을 적용)을 쓴다. 기존 테스트가 `SettlementJobRunView`의 필드 목록이나 `jobRuns`·`search`의 인자 수에 기대면 호출부만 고친다(Global Constraints의 (4)·(5)).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "V12 스키마와 실행 기록의 실패 코드·실패 상세, 실행 하나 조회".

---

### Task 2: 실행 소유를 잃은 작업의 응답, 청구 작업 중단과 전송 순서 (설계 §5.5, §5.8, §6 HL-1~HL-7·RL-1)

**Files:**
- Create: `settlement/application/AcquisitionSubmitHaltedException.java`, `src/test/java/com/paymentlab/support/TestGatewayFaults.java`, `src/test/java/com/paymentlab/settlement/batch/SubmitAcquisitionHaltTest.java`
- Modify: `gateway/port/AcquisitionSubmitResult.java`, `gateway/adapter/HttpSettlementGateway.java`, `settlement/application/AcquisitionSubmitter.java`, `RunLostException.java`, `RunFailureCode.java`, `SettlementProperties.java`, `settlement/batch/SubmitAcquisitionJob.java`, `settlement/infrastructure/AcquisitionRequestRepository.java`, `ops/application/OpsErrorCode.java`, `ops/api/OpsErrorHandler.java`, `OpsProblems.java`, `src/main/resources/application.yml`
- Test: `settlement/application/AcquisitionSubmitterTest.java`, `SettlementPropertiesTest.java`, `gateway/adapter/HttpSettlementGatewayTest.java`, `ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: Task 1의 `RunFailureCode`.
- Produces:
  - `AcquisitionSubmitResult.Unknown(String reason, boolean noResponse)`. 한 인자 생성자를 남겨 `noResponse = false`로 둔다. `HttpSettlementGateway.submit`은 `RestClientException`을 잡은 자리에서만 `noResponse = true`를 준다(`classify`가 만드는 `Unknown`은 모두 false).
  - `AcquisitionSubmitter.submitOne(long requestRowId, RunContext run) -> Submission`. `record Submission(AcquisitionRequestStatus status, Delivery delivery)`, `enum Delivery { NOT_SENT, RESPONDED, NO_RESPONSE }`. `NOT_SENT`는 전송하지 않은 것(이미 확정, 상쇄), `NO_RESPONSE`는 보냈고 결과가 `Unknown(noResponse = true)`, 그 밖은 `RESPONDED`다.
  - `SettlementProperties.Submit(int haltAfterUnresponsive)`(`settlement.submit.*`), 레코드 구성 요소 `submit`. 기존 보조 생성자는 기본값(`5`)으로 채운다.
  - `AcquisitionSubmitHaltedException(String provider, int consecutive)`(메시지에 청구 ID·금액 없음). `RunFailureCode.of`가 `SETTLEMENT_PROVIDER_UNRESPONSIVE`로 대응한다.
  - `SubmitAcquisitionJob`의 전송 루프: `NO_RESPONSE`면 연속 건수를 올리고, `RESPONDED`면 0으로 되돌리고, `NOT_SENT`면 그대로 둔다. `halt-after-unresponsive`에 닿으면 남은 청구를 보내지 않고 `AcquisitionSubmitHaltedException`을 던진다.
  - `AcquisitionRequestRepository.findSubmittableIds(provider, upTo)`의 순서: `submitCount = 0`인 것을 `id` 순으로 먼저, 그다음 `submitCount > 0`인 것을 `submittedAt`, `id` 순으로. 조건(`CREATED`·`UNKNOWN`, `businessDate ≤ upTo`)은 그대로다.
  - `RunLostException.runId()`. `OpsErrorHandler`: `RunLostException` → 409 `SETTLEMENT_RUN_LOST`, 본문 속성 `runId`. `AcquisitionSubmitHaltedException` → 502 `SETTLEMENT_PROVIDER_UNRESPONSIVE`.
  - `TestGatewayFaults`(테스트 지원, `SettlementGateway` 스파이를 받는다): `void neverReaches(SettlementGateway spy, Predicate<AcquisitionSubmission> which)`(전송을 막고 `Unknown("COMMUNICATION_ERROR", true)`), `void losesResponseAfterAccepting(SettlementGateway spy, Predicate<AcquisitionSubmission> which)`(`callRealMethod()` 뒤 같은 `Unknown`), `void garbles(SettlementGateway spy, Predicate<AcquisitionSubmission> which)`(실제로 보내고 `Unknown("INVALID_RESPONSE", false)`), `void heal(SettlementGateway spy)`(`Mockito.reset`).

- [ ] **Step 1: 실패 테스트**

```java
// SubmitAcquisitionHaltTest — @TestPropertySource(properties = "settlement.submit.halt-after-unresponsive=3"), @MockitoSpyBean SettlementGateway
@Test void haltsAfterThreeConsecutiveUnresponsiveRequests() { /* HL-1: 청구 6건, 전부 닿지 않음 → AcquisitionSubmitHaltedException. 실행 FAILED·SETTLEMENT_PROVIDER_UNRESPONSIVE. 게이트웨이 submit 3번. 3건 UNKNOWN(submit_count 1), 3건 CREATED(submit_count 0). 실행 요약 unknown = 3 */ }
@Test void acceptedRequestBetweenUnresponsiveOnesResetsTheCount() { /* HL-2: 무응답 2, 접수 1, 무응답 2 → SUCCEEDED, unknown 4 */ }
@Test void rerunAfterRecoverySendsUnsentFirstThenResendsWithSameRequestId() { /* HL-3: HL-1 뒤 heal → 6건 모두 ACCEPTED. submit 호출 순서: 보낸 적 없는 3건(id 순) 뒤에 앞의 3건, requestId는 처음과 같다 */ }
@Test void requestNotSentNeitherCountsNorResets() { /* HL-4: 무응답 2건과 1건 사이에 이미 ACCEPTED인 청구(SQL로 상태를 바꾼다)가 낀다 → 셋째 무응답에서 멈춘다 */ }
@Test void garbledResponsesDoNotHaltAndResetTheCount() { /* HL-5: garbles 4건 연속 → SUCCEEDED(unknown 4). 무응답 2, 해석 불가 1, 무응답 2 → 멈추지 않는다 */ }
@Test void unresponsiveHeadDoesNotStarveLaterRequests() { /* HL-6: id가 앞선 3건만 계속 닿지 않음. 첫 실행은 그 3건에서 FAILED. 둘째 실행은 뒤의 3건을 먼저 보내 ACCEPTED로 만든 뒤 앞의 3건에서 다시 FAILED */ }
@Test void resendOrderRotatesByLastSubmissionTime() { /* HL-7: 6건을 모두 한 번씩 보내 UNKNOWN으로 만든다(submitted_at 동일). 시계를 옮기고 실행 → id 순 앞 3건에서 멈춤. 시계를 다시 옮기고 실행 → 닿지 못했던 3건을 먼저 보내 확정. 시계를 옮기지 않은 대조 실행에서는 submitted_at이 같아 id 순이다 */ }
// AcquisitionSubmitterTest
@Test void submitOneReportsDelivery() { /* 확정된 청구 → NOT_SENT, 접수 → RESPONDED, garbles → RESPONDED·UNKNOWN, neverReaches → NO_RESPONSE·UNKNOWN */ }
// HttpSettlementGatewayTest
@Test void connectionFailureIsUnknownWithNoResponseButUnparsableBodyIsNot() { /* 연결 거부·timeout → Unknown("COMMUNICATION_ERROR", true). 해석할 수 없는 본문·5xx → noResponse false */ }
// SettlementPropertiesTest
@Test void haltAfterUnresponsiveMustBePositive() {}
// OpsSettlementApiTest
@Test void haltedSubmitIs502WithRunFailed() { /* POST /jobs SUBMIT_ACQUISITION → 502 SETTLEMENT_PROVIDER_UNRESPONSIVE, GET /job-runs에 FAILED와 그 코드 */ }
@Test void lostRunIs409WithRunId() { /* RL-1: 업로드 적재가 hooks.afterChunkCommitted에서 멈춘 동안 lease를 넘기고 다른 작업을 시작해 ABANDONED로 만든 뒤 푼다 → 409 SETTLEMENT_RUN_LOST, 본문 runId = 그 실행. POST /jobs의 내려받기 적재도 같다 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SubmitAcquisitionHaltTest' --tests '*AcquisitionSubmitterTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `submitOne`의 반환형이 바뀌므로 호출부와 기존 테스트의 단언을 `.status()`로 고친다. `HttpSettlementGatewayTest`에서 통신 실패(timeout, 연결 거부)의 결과를 `new Unknown("COMMUNICATION_ERROR")`와 비교하던 단언은 `new Unknown("COMMUNICATION_ERROR", true)`로 고친다(레코드의 동등성에 `noResponse`가 들어간다. 142~157행 부근이고 `grep -n 'new Unknown(' src/test`로 나머지를 찾는다). 통신 실패가 아닌 `Unknown`의 기대값은 그대로다. `application.yml`에 `settlement.submit.halt-after-unresponsive`를 주석과 함께 더한다. `RunLostException`을 500으로 기대하던 기존 테스트가 있으면 409로 고친다(`grep -rn "RunLost" src/test`로 운영 API 단언을 찾는다).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS. 전송 순서 때문에 깨진 기존 테스트는 Global Constraints의 (3)에 해당하는지 확인하고 고친다(재전송 순서를 단언하던 것만). 청구의 상태·건수 기대가 달라졌다면 멈추고 보고한다.
- [ ] **Step 5: 커밋** — "실행 소유를 잃은 작업의 409, 연속 무응답에서 멈추는 청구 작업과 전송 순서".

---

### Task 3: 내려받은 시각, 중단 파일의 거부 사유, 파일 조회 (설계 §5.2 `downloaded_at`·"`LOADING` 파일의 `reject_reason`", §5.6 "실패 상세"의 파일 ID·선완료, §5.9 `GET /source-files`, §6 AS-7'·RV-9)

**Files:**
- Create: `ops/application/SourceFileView.java`, `SourceFilePage.java`, `src/test/java/com/paymentlab/support/SourceFileFixtures.java`
- Modify: `settlement/domain/ImportFile.java`, `settlement/infrastructure/ImportFileRepository.java`, `settlement/application/SourceFileImporter.java`, `SourceFileRejectedException.java`, `settlement/batch/ImportSourceFileJob.java`, `ops/application/OpsSettlementService.java`, `ops/api/OpsSettlementController.java`
- Test: `settlement/application/SourceFileImporterTest.java`, `settlement/batch/ImportSourceFileJobTest.java`, `ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: Task 1의 `FailureNote`, V12의 `import_file.downloaded_at`.
- Produces:
  - `ImportFile`: `downloadedAt()`, `void markDownloaded(Instant now)`, `void noteStuck(RejectReason reason)`(`LOADING`이 아니면 `IllegalStateException`), `markLoaded(Instant)`가 `rejectReason`을 비운다.
  - `SourceFileImporter.importDownloaded(SourceType type, String source, LocalDate businessDate, byte[] content, RunContext run) -> ImportSummary`: `importFile`과 같되, 이 해시의 파일 행(새로 만든 것이든 이미 있던 것이든, `LOADING`·`LOADED`·`REJECTED` 모두)에 `downloaded_at = 지금`을 적는다. 순서가 중요하다. 받은 바이트의 해시로 기존 행을 **선완료보다 먼저** 찾아, 있으면 그때 적는다(같은 바이트가 `LOADING`으로 남아 있고 그 선완료가 거부되는 경우에도 내려받은 사실이 남아야 한다. 지급 예정이라면 결제사의 영업일은 이미 닫혔다). 기존 행이 없으면 선완료 뒤 새 행을 만든 직후에 적는다. 새 파일을 거부해 `REJECTED` 행을 만든 경우와 이미 `REJECTED`인 행을 만난 경우에는 적은 뒤에 `SourceFileRejectedException`을 던진다. 적는 트랜잭션은 `guard.requireOwned`로 시작한다. `importFile`(업로드)은 `downloaded_at`을 건드리지 않는다.
  - 선완료(`resume`)의 재파싱이 거부되면: 별도 쓰기 트랜잭션(`requireOwned`)에서 그 `LOADING` 행에 `noteStuck(reason)`을 적고, `SourceFileRejectedException(reason, loadingFileId, 그 파일의 영업일, Phase.PRECOMPLETION)`을 던진다. 그 파일이 넣어 둔 레코드는 건드리지 않는다.
  - `SourceFileRejectedException`: `Long importFileId()`, `LocalDate businessDate()`(그 파일 행의 영업일. 파일 행이 없으면 null), `FailureNote.Phase phase()`. 기존 한 인자 생성자는 `(reason, null, null, LOAD)`. 새 파일 거부는 만든 행의 ID와 영업일을, 이미 거부된 파일은 그 행의 것을, 선완료 거부는 그 `LOADING` 파일의 것을 싣는다.
  - `ImportSourceFileJob`: 내려받기는 `importDownloaded`, 업로드는 `importFile`. 실패 노트의 영업일은 예외의 `businessDate()`가 있으면 그것, 없으면 받으려던 영업일이다. 파일 ID와 단계도 예외의 것을 싣는다(D의 내려받기가 D−3에 남은 중단 파일의 선완료에서 막혔으면 노트의 날짜는 D−3이다).
  - `ImportFileRepository.search(SourceType type, String source, LocalDate businessDate, ImportFileStatus status, Pageable) -> Page<ImportFile>`(null은 조건 없음, `id` 내림차순).
  - `SourceFileView(long id, String type, String source, LocalDate businessDate, String status, String rejectReason, String completeness, int rowCount, int insertedCount, int duplicateCount, int conflictCount, String importedBy, Instant createdAt, Instant completedAt, Instant reconciledAt, Instant downloadedAt)`, `SourceFilePage(List<SourceFileView> items, int page, int size, long totalElements)`.
  - 운영 API `GET /source-files?type=&source=&businessDate=&status=&page=&size=` → 200 / 400. 조건은 모두 선택이다.
  - `SourceFileFixtures`(테스트 지원. "설정이 달랐을 때 거부됐던 파일"과 "규칙이 바뀌어 다시 읽을 수 없는 중단 파일"을 원본 바이트를 건드리지 않고 만든다. 테스트 클래스가 `@MockitoSpyBean SourceFileParser`를 두고 넘긴다): `void rejectWhen(SourceFileParser spy, SourceType type, String source, LocalDate businessDate, RejectReason reason)`(그 종류·출처·영업일의 파싱만 `SourceFileRejectedException(reason)`을 던지고 나머지는 실제 파서를 탄다), `void rejectContent(SourceFileParser spy, byte[] content, RejectReason reason)`(그 바이트와 같은 내용의 파싱만 거부한다. 같은 종류·출처·영업일의 두 파일 가운데 하나만 거부시킬 때 쓴다), `void acceptAgain(SourceFileParser spy)`(`Mockito.reset`. 설정을 고친 것에 해당한다), `Map<String, Object> row(JdbcTemplate jdbc, long importFileId)`(`content`를 뺀 컬럼), `byte[] content(JdbcTemplate jdbc, long importFileId)`, `long recordCount(JdbcTemplate jdbc, long importFileId)`(네 레코드 테이블의 합). 운영 코드에 장애 주입 분기를 넣지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
// SourceFileImporterTest
@Test void downloadMarksNewLoadedFile() {}
@Test void downloadMarksNewRejectedFileBeforeThrowing() { /* 거부된 새 파일의 REJECTED 행에 downloaded_at, 예외에 그 행의 ID */ }
@Test void downloadOfKnownBytesMarksExistingRowWhateverItsStatus() { /* 업로드로 LOADED인 행, 업로드가 거부돼 생긴 REJECTED 행(rejectWhen) → 같은 바이트를 내려받으면 downloaded_at만 생긴다. 레코드·건수·상태 그대로 */ }
@Test void downloadOfBytesStuckInLoadingIsMarkedEvenThoughPrecompletionIsRejected() { /* 업로드가 첫 청크 뒤 중단돼 LOADING인 파일과 같은 바이트를 내려받는데 재파싱이 거부된다(rejectWhen) → 예외는 PRECOMPLETION, 그 LOADING 행에 downloaded_at과 reject_reason이 모두 있다 */ }
@Test void uploadNeverMarksDownloaded() {}
@Test void rejectedPrecompletionWritesReasonOnLoadingRowAndKeepsItsRecords() { /* 첫 청크 뒤 중단 → rejectWhen(그 파일의 종류·출처·영업일, MALFORMED_ROW) → 같은 출처의 다른 영업일 파일 적재: SourceFileRejectedException(MALFORMED_ROW, 그 파일 ID, 그 파일의 영업일, PRECOMPLETION). 행은 LOADING·reject_reason MALFORMED_ROW, 레코드 수 그대로. 새 파일의 행은 없다 */ }
@Test void successfulPrecompletionClearsTheReason() { /* 위에 이어 acceptAgain 뒤 적재 → 중단 파일 LOADED, reject_reason NULL, 새 파일도 LOADED */ }
// ImportSourceFileJobTest
@Test void failureDetailCarriesFileIdAndPrecompletionPhase() { /* AS-7': D−3 영업일의 중단 파일이 D의 내려받기를 막는다 → 노트가 "date={D−3} reason=… file={LOADING 행 ID} phase=PRECOMPLETION"(날짜는 작업의 D·D−1이 아니다). 새 파일 거부 → "date={그 파일의 영업일} reason=… file={REJECTED 행 ID}", phase 없음 */ }
@Test void downloadJobMarksBothDatesAndUploadJobMarksNone() {}
// OpsSettlementApiTest
@Test void sourceFilesAreListedByFilterWithoutContent() { /* RV-9: 상태·종류·출처·영업일로 거른다. 응답에 content·contentHash가 없다. downloadedAt이 내려받은 파일에만 있다 */ }
@Test void sourceFileQueriesRejectMalformedParameters() { /* type=X, status=X, businessDate=2026-13-01, size=0, 빈 source → 400 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SourceFileImporterTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `SourceFileImporter`의 공개 메서드 둘이 한 구현(내려받았는지 여부만 다른 내부 메서드)을 쓰게 한다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS. 기존 적재·대사 테스트의 기대는 바뀌지 않아야 한다(`downloaded_at`은 어떤 판정에도 아직 쓰이지 않는다).
- [ ] **Step 5: 커밋** — "원천 파일의 내려받은 시각과 끝낼 수 없는 중단 파일의 사유, 파일 목록 조회".

---

### Task 4: 원천 파일 재검증 (설계 §5.7, §5.9 `revalidate`, §6 RV-1\~RV-7·RV-10\~RV-12)

**Files:**
- Create: `settlement/application/SourceFileNotFoundException.java`, `SourceFileAlreadyLoadedException.java`, `ops/api/SourceFileRevalidateRequest.java`
- Modify: `settlement/application/SettlementJobRunner.java`, `SourceFileImporter.java`, `settlement/domain/ImportFile.java`, `settlement/infrastructure/ImportFileRepository.java`, 네 레코드 리포지토리(`ProviderTransactionRecordRepository`, `AcquisitionRecordRepository`, `PayoutRecordRepository`, `DepositRecordRepository`), `settlement/batch/ImportSourceFileJob.java`, `ops/application/OpsSettlementService.java`, `OpsErrorCode.java`, `OpsAuditLog`(상수 둘), `ops/api/OpsSettlementController.java`, `OpsErrorHandler.java`, `OpsProblems.java`
- Test: `settlement/application/SettlementJobRunnerTest.java`, `SourceFileImporterTest.java`, `settlement/batch/ImportSourceFileJobTest.java`, `CloseSettlementJobTest.java`(RV-7), `ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: Task 3의 `noteStuck`, 선완료 거부의 예외, `SourceFileFixtures`.
- Produces:
  - `SettlementJobRunner.run(JobRequest request, Runnable startCheck, Consumer<RunContext> body, Consumer<RunContext> onSuccessInFinishTx)`. `startCheck`는 시작 트랜잭션 안에서 배타 검사와 미완료 회차 검사 뒤, 실행 행을 넣기 전에 돈다. 던지면 시작 트랜잭션이 롤백돼 실행 행도 만료 실행의 중단 처리도 남지 않는다. 기존 두 `run`은 빈 확인으로 이것을 부른다.
  - `ImportFile`: `void reject(RejectReason reason)`(`LOADING` → `REJECTED`: `rejectReason`을 적고 `completeness = null`, `rowCount`와 처리 건수 셋을 0으로), `void reopenForLoad(Completeness completeness, int rowCount)`(`REJECTED` → `LOADING`: `rejectReason = null`), `void changeRejectReason(RejectReason reason)`(`REJECTED`일 때만).
  - 네 레코드 리포지토리에 `@Modifying int deleteByImportFileId(long importFileId)`.
  - `SourceFileImporter.revalidate(long importFileId, RunContext run) -> ImportSummary`(`Propagation.NEVER`). 순서:
    1. 대상이 `REJECTED`이면 같은 (종류, 출처)의 `LOADING` 파일을 기존 선완료와 같은 코드로 끝낸다. 거부되면 Task 3의 예외(`PRECOMPLETION`)가 그대로 나가고 대상은 건드리지 않는다.
    2. 저장된 원본을 지금의 규칙으로 파싱한다.
    3. `LOADING`·통과 → 기존 `load`(처음부터 다시 훑고 `LOADED`). `LOADING`·거부 → 한 트랜잭션(`requireOwned`)에서 네 테이블의 그 파일 행을 지우고 `reject(reason)`, 커밋한 뒤 `SourceFileRejectedException(reason, id, 영업일, REVALIDATION)`. `REJECTED`·통과 → 트랜잭션 하나(`requireOwned` → `reopenForLoad` → **커밋**)를 끝낸 다음, 트랜잭션 **밖에서** 기존 `load`를 부른다(`load`는 청크마다 자기 트랜잭션을 열고 커밋 뒤에 훅을 부른다. 바깥 트랜잭션으로 감싸면 청크 커밋과 중단 후 재시작이 사라진다). `REJECTED`·거부 → 사유가 다르면 `changeRejectReason`, 같은 예외.
    4. `downloaded_at`은 어느 경우에도 바꾸지 않는다.
  - `ImportSourceFileJob.revalidate(long importFileId, String triggeredBy, String reason) -> Revalidated`: 파일 행을 잠금 없이 읽어(없으면 `SourceFileNotFoundException`) 종류·출처·영업일로 `JobRequest`(그 종류의 `IMPORT_*`, scope = 출처)를 만든다. `startCheck`에서 행을 다시 읽어 없으면 `SourceFileNotFoundException`, `LOADED`면 `SourceFileAlreadyLoadedException`. 본문은 첫 쓰기 트랜잭션(`requireOwned`)에서 요약에 `importFileId` = 그 파일의 실제 ID, `files`·`inserted`·`duplicates`·`conflicts` = 0을 넣고 `saveProgress`로 저장한 뒤(실패한 실행의 요약에도 대상이 남는다. `CloseSettlementJob.resume`이 회차 ID를 먼저 저장하는 것과 같다) `importer.revalidate`를 부른다. 거부를 잡는 자리에서 실패 노트(예외의 영업일·파일 ID·단계)를 더한다. 반환은 `Revalidated(JobRunSummary summary, ImportFileStatus before, ImportFileStatus after)`이고, `before`는 `startCheck`가 읽은 상태다(작업 시작 잠금 아래에서 읽었고 배타 때문에 실행이 끝날 때까지 다른 실행이 바꾸지 못한다). 대상 파일의 재파싱이 거부된 경우의 `SourceFileRejectedException`에는 `ImportFileStatus statusBefore()`, `statusAfter()`를 싣는다(선완료 거부는 둘 다 null).
  - `OpsSettlementService.revalidate(long importFileId, String reason, String operatorId) -> JobRunSummary`: 사유 검증(1~200자) → `importSourceFileJob.revalidate` → 반환값의 `before`·`after`, 또는 `SourceFileRejectedException`의 `statusBefore()`·`statusAfter()`가 null이 아니면 감사 로그(Global Constraints)를 남기고, 예외였으면 다시 던진다. 파일을 따로 읽지 않는다.
  - 운영 API `POST /source-files/{id}/revalidate`, 본문 `SourceFileRevalidateRequest(String reason)` → 200(실행 요약) / 400 `INVALID_REQUEST`·`SOURCE_FILE_REJECTED` / 404 `SOURCE_FILE_NOT_FOUND` / 409 `SOURCE_FILE_ALREADY_LOADED`·`SETTLEMENT_JOB_RUNNING`·`SETTLEMENT_CLOSE_IN_PROGRESS`·`SETTLEMENT_RUN_LOST`.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementJobRunnerTest
@Test void startCheckFailureLeavesNoRunRowAndNoAbandonment() { /* lease가 지난 RUNNING 행이 있는 상태에서 startCheck가 던진다 → 실행 행이 늘지 않고 그 행은 RUNNING 그대로 */ }
@Test void startCheckRunsAfterExclusionChecks() { /* 배타인 실행이 RUNNING이면 startCheck는 불리지 않고 SettlementJobRunningException */ }
// ImportSourceFileJobTest — @MockitoSpyBean SourceFileParser. 거부는 SourceFileFixtures.rejectWhen, 중단은 hooks.afterChunkCommitted로 만든다
@Test void rejectedFileThatNowPassesIsLoadedWithSameBytes() { /* RV-1: rejectWhen으로 거부시킨 내려받기(REJECTED 행) → acceptAgain → revalidate → LOADED, 레코드 적재, content·content_hash 그대로, reconciled_at NULL. 대사 뒤 그 영업일의 SOURCE_FILE_MISSING이 풀린다 */ }
@Test void rejectedFileThatStillFailsStaysRejectedWithCurrentReason() { /* RV-2: SourceFileRejectedException. 실행 FAILED·SOURCE_FILE_REJECTED·"phase=REVALIDATION". 저장된 사유와 다르면 바뀐다 */ }
@Test void stuckLoadingFileBecomesRejectedAndItsRowsArePurged() { /* RV-3: 재검증 전 그 출처의 적재는 실패. 재검증 → REJECTED, 그 파일의 레코드 0건, row_count·건수 0, completeness NULL. 다른 파일(다른 출처, 같은 출처의 LOADED 파일)의 레코드 수 그대로. 그 뒤의 적재 성공 */ }
@Test void interruptedLoadingFileIsFinishedByRevalidation() { /* RV-4: LOADED, 레코드가 중단 없이 적재한 것과 같고 중복 없음 */ }
@Test void loadedOrUnknownFileIsRejectedBeforeAnyRunRow() { /* RV-5: SourceFileAlreadyLoadedException / SourceFileNotFoundException, 실행 기록이 늘지 않는다 */ }
@Test void revalidationIsExclusiveWithImportOfSameSourceAndWithReconcile() { /* RV-6: 같은 종류·출처의 적재가 훅에서 멈춘 동안, 대사가 멈춘 동안 → SettlementJobRunningException. 미완료 회차가 있으면 SettlementCloseInProgressException. 파일 그대로 */ }
@Test void rejectedTargetWaitsForStuckLoadingFileOfSameSource() { /* RV-10: 입금 파일로 만든다(DepositFile로 내용을 자유롭게 짤 수 있다. 같은 계좌·같은 영업일, X = {r1, r2}, Y = {r1, r3}. 겹치는 r1이 X의 첫 행이어야 중단된 X가 r1을 이미 넣어 둔 상태가 된다). 준비 순서: rejectContent(Y) → Y 업로드(REJECTED) → acceptAgain → X 업로드를 첫 청크(r1) 뒤 중단(LOADING, r1의 레코드가 X 소유로 있다. 청크 크기 1) → rejectContent(X). Y 재검증 → 선완료 거부, Y는 REJECTED 그대로, X는 LOADING·레코드 그대로·reject_reason만. 실패 상세에 X의 ID와 PRECOMPLETION. X 재검증 → REJECTED·레코드 0. Y 재검증 → LOADED, r1과 r3이 모두 import_file_id = Y인 레코드로 있다(X가 넣었던 r1에 중복으로 묶이지 않았다), duplicates 0 */ }
@Test void resumableLoadingFileIsFinishedBeforeTheRejectedTarget() { /* RV-11: RV-10의 준비에서 마지막 rejectContent(X)를 하지 않는다 → Y 재검증이 X를 먼저 끝내고(LOADED, r1·r2) Y를 적재한다(LOADED, r3만 새로 들어가고 r1은 duplicates 1, r1의 레코드는 X 소유 그대로) */ }
@Test void secondRevalidationOfSameFileNeverLoadsTwice() { /* RV-12: 앞의 것이 훅에서 멈춘 동안 → SettlementJobRunningException. 앞의 것이 끝난 뒤 → SourceFileAlreadyLoadedException. 실행 기록은 앞의 것 하나, 레코드 한 벌 */ }
@Test void reopenedFileInterruptedAfterFirstChunkStaysLoadingAndIsResumed() { /* REJECTED·통과 경로에서 첫 청크가 커밋된 직후 중단(hooks.afterChunkCommitted) → 파일 LOADING, 첫 청크의 레코드가 커밋돼 있다(바깥 트랜잭션으로 묶이지 않았다). 같은 출처의 다음 적재(또는 다시 재검증)가 끝내 LOADED, 레코드 중복 없음 */ }
@Test void runSummaryCarriesTheTargetFileIdEvenWhenTheRunFails() { /* 성공, 대상 거부, 선완료 거부 모두에서 실행 요약의 importFileId = 대상 파일 ID */ }
@Test void revalidationNeverTouchesDownloadedAt() {}
// CloseSettlementJobTest
@Test void closeIsNotReadyRightAfterRevalidation() { /* RV-7: 재검증으로 LOADED가 된 뒤 대사 전에 마감 → SettlementCloseNotReadyException(JOB_AFTER_RECONCILE, UNRECONCILED_FILE) */ }
// OpsSettlementApiTest
@Test void revalidateEndpointReturnsSummaryAndAuditsTheChange() { /* 200, counts.importFileId. 감사 로그 REVALIDATE_SOURCE_FILE·IMPORT_FILE·REJECTED→LOADED 1건 */ }
@Test void revalidateRejectionIs400AndIsAuditedWithTheStatesThisRunSaw() { /* LOADING→REJECTED 400·감사 1건, REJECTED→REJECTED 400·감사 1건. 선완료 거부(대상을 건드리지 않음)와 404·409는 감사 0건 */ }
@Test void auditStatesComeFromTheRunNotFromALaterRead() { /* @MockitoSpyBean ImportSourceFileJob: revalidate가 실제 실행을 끝내고(REJECTED→LOADED) 반환하기 직전에 그 파일 행의 status를 SQL로 REJECTED로 바꿔 둔다(doAnswer: callRealMethod → UPDATE → 결과 반환. 실행이 끝난 뒤 다른 실행이 상태를 바꾼 것을 흉내 낸다) → 감사 로그의 뒤 상태는 LOADED다(실행이 돌려준 값). 파일을 다시 읽어 구했다면 REJECTED가 적힌다. 같은 파일을 순서대로 두 번 재검증한 경우의 두 건(LOADING→REJECTED, REJECTED→LOADED)도 확인한다 */ }
@Test void revalidateErrorCodes() { /* 409 SOURCE_FILE_ALREADY_LOADED, 404 SOURCE_FILE_NOT_FOUND, 빈 사유·201자 400 */ }
@Test void revalidateWithBadIdsIsClientError() { /* Review Focus 3 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*ImportSourceFileJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 재검증은 `SourceFileImporter`의 기존 `parse`·`load`·`loadChunk`를 그대로 쓴다. 지우기와 `reject`가 한 트랜잭션인지, 그 트랜잭션이 `requireOwned`로 시작하는지 확인한다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "원천 파일 재검증: 중단·거부된 파일을 지금의 규칙으로 다시 판정".

---

### Task 5: 운영 API의 비동기 실행 (설계 §5.6 "요청"·"실행기", §5.9 `POST /jobs`, §6 AS-1~AS-6)

**Files:**
- Create: `settlement/application/JobMode.java`, `SettlementAsyncExecutor.java`, `SettlementAsyncBusyException.java`, `ops/api/StrictBooleanDeserializer.java`
- Modify: `settlement/application/SettlementJobRunner.java`, `SettlementProperties.java`, `settlement/batch/SubmitAcquisitionJob.java`, `ImportSourceFileJob.java`, `ReconcileJob.java`, `CloseSettlementJob.java`, `ops/api/SettlementJobRequest.java`, `OpsSettlementController.java`, `OpsErrorHandler.java`, `OpsProblems.java`, `ops/application/OpsSettlementService.java`, `OpsErrorCode.java`, `src/main/resources/application.yml`
- Test: `settlement/application/SettlementJobRunnerTest.java`, `SettlementPropertiesTest.java`, `ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: Task 4의 `run(request, startCheck, body, onSuccess)`, Task 1의 실패 코드.
- Produces:
  - `JobMode { SYNC, ASYNC }`.
  - `SettlementProperties.Job(Duration lease, int asyncThreads)`(`settlement.job.async-threads`). 한 인자 생성자를 남겨 기본값 `2`로 채운다.
  - `SettlementAsyncExecutor`: `boolean tryReserve()`(여유 하나를 잡는다. 없으면 false), `void release()`, `void execute(Runnable task)`(잡아 둔 여유로 돌리고 끝나면 놓는다). 스레드는 `async-threads`개의 데몬 스레드이고 대기열이 없다. 앱이 내려갈 때 돌던 작업을 기다리지 않는다. 공개 생성자 `SettlementAsyncExecutor(int threads)`를 두고 Spring 빈은 설정값으로 그것을 부른다(테스트가 크기 1의 실행기를 직접 만든다).
  - `SettlementJobRunner.run(JobRequest request, JobMode mode, Runnable startCheck, Consumer<RunContext> body, Consumer<RunContext> onSuccessInFinishTx) -> JobRunSummary`. `ASYNC`: `tryReserve()`가 false면 `SettlementAsyncBusyException`(실행 행 없음) → 시작 트랜잭션(실패하면 `release()` 뒤 그 예외) → 본문·종료·실패 기록을 실행기에 넘긴다(동기와 같은 코드) → `JobRunSummary(runId, type, businessDate, scope, RUNNING, Map.of())`를 돌려준다. 실행기에서 난 예외는 `markFailed`가 기록하고 밖으로 나가지 않는다. `RunLostException`은 WARN 로그만 남긴다.
  - 네 작업 클래스에 `JobMode`를 받는 `run` 오버로드: `SubmitAcquisitionJob.run(date, provider, triggeredBy, reason, mode)`, `ImportSourceFileJob.run(type, date, provider, triggeredBy, reason, mode)`, `ReconcileJob.run(date, triggeredBy, reason, mode)`, `CloseSettlementJob.run(date, triggeredBy, reason, mode)`. 기존 시그니처는 `SYNC`로 넘긴다. 업로드와 재검증에는 없다.
  - `SettlementJobRequest(String jobType, String businessDate, String provider, String reason, @JsonDeserialize(using = StrictBooleanDeserializer.class) Boolean async)`. `StrictBooleanDeserializer`는 JSON 토큰이 `true`·`false`일 때만 받고 그 밖(문자열, 숫자, 객체, 배열)은 역직렬화 예외를 던진다(→ 기존 처리기의 400). `null`은 Jackson이 역직렬화기를 부르지 않고 null로 두므로 생략과 같다. 필드 전용으로 두는 이유는 `shared/JsonStrictnessConfig`가 문자열·정수 대상의 암묵 변환만 막고 불리언 대상은 막지 않으며(`"true"`와 `1`이 `Boolean`으로 바뀐다), 그 전역 설정을 바꾸면 기존 API의 동작이 달라지기 때문이다. `OpsSettlementService.runJob(..., boolean async)`.
  - `POST /jobs`: `async`가 참이면 202, 본문은 위의 요약, `Location: /v1/ops/settlement/job-runs/{runId}`. 400과 시작 트랜잭션의 409는 동기와 같다. `SettlementAsyncBusyException` → 503 `SETTLEMENT_ASYNC_BUSY`.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementJobRunnerTest
@Test void asyncReturnsRunningAndFinishesOnTheExecutor() { /* 본문을 래치로 멈춘다 → 반환값 RUNNING·빈 counts, 행 RUNNING. 풀면 SUCCEEDED이고 요약의 건수가 저장된다(상한 5초 폴링) */ }
@Test void asyncBusyCreatesNoRunRow() { /* AS-4: 크기 1의 SettlementAsyncExecutor로 만든 실행기(빈과 같은 협력자)로 하나를 멈춰 둔 뒤 배타가 아닌 다른 작업 → SettlementAsyncBusyException, 실행 행이 늘지 않는다. 앞의 것이 끝나면 받는다 */ }
@Test void asyncReleasesItsSlotWhenStartFails() { /* 배타에 걸려 시작이 실패한 뒤에도 여유가 그대로다(async-threads번 연속 실패 뒤 정상 요청이 받아들여진다) */ }
@Test void asyncBodyFailureIsRecordedAndReleasesTheSlot() { /* FAILED·failure_code, 예외가 호출자에게 가지 않는다 */ }
// SettlementPropertiesTest
@Test void asyncThreadsMustBePositive() {}
// OpsSettlementApiTest
@Test void asyncReconcileIs202ThenSucceeds() { /* AS-1: hooks.beforeIssueWrite에서 멈춘다 → 202, status RUNNING, Location. GET /job-runs/{id} RUNNING. 풀면 SUCCEEDED이고 summary의 건수가 값까지 동기 실행과 같다(같은 준비를 두 번 만든다: 한 번은 동기로 실행해 counts를 얻고, 데이터를 비운 뒤 다시 준비해 비동기로 실행한 summary와 Map 전체를 비교한다) */ }
@Test void asyncStartConflictsAnswerImmediately() { /* AS-2: 배타인 작업이 실행 중 → 409 SETTLEMENT_JOB_RUNNING, 미완료 회차 → 409 SETTLEMENT_CLOSE_IN_PROGRESS. 실행 기록이 늘지 않는다 */ }
@Test void asyncImportFailureIsVisibleOnTheRun() { /* AS-3: 내려받기 미수신 → 202, 실행 FAILED·SETTLEMENT_SOURCE_UNAVAILABLE */ }
@Test void asyncCloseNotReadyIsAFailedRun() { /* 대사 없이 async 마감 → 202, 실행 FAILED·SETTLEMENT_CLOSE_NOT_READY, 회차 0건 */ }
@Test void asyncBusyIs503() { /* AS-4의 응답: 기본 크기 2의 실행기를 배타가 아닌 작업 둘(결제사 A·B의 적재를 훅에서 멈춘다)로 채운 뒤 → 503 SETTLEMENT_ASYNC_BUSY, 실행 기록이 늘지 않는다. 하나가 끝난 뒤에는 202 */ }
@Test void syncIsUnchangedWhenAsyncIsAbsentOrFalse() { /* AS-5: 200, counts가 채워진 응답 */ }
@Test void asyncRunThatLostItsLeaseCannotWrite() { /* AS-6: 비동기 적재가 청크 사이에서 멈춘 동안 lease를 넘기고 다른 작업을 시작 → ABANDONED. 풀어도 레코드가 늘지 않는다 */ }
@Test void asyncFlagMustBeBooleanOrAbsent() { /* Review Focus 2 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementJobRunnerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 테스트의 실행기 크기는 `@TestPropertySource`를 늘리지 않도록 기본값 2를 그대로 쓴다(AS-4는 둘을 멈춘다). `application.yml`에 `settlement.job.async-threads`를 더한다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "운영 API의 비동기 작업 실행".

---

### Task 6: 단계 판정과 영업일 조회 (설계 §5.2 영업일 행, §5.3 "단계가 끝났다"·"닫혔다"·"①의 기한"·"막혔다"·"실행 조건"·"⑤"·"⑥"·"후보 평가와 미완료 회차"·"영업일이 끝났다", §5.9 `schedule/days`, §5.10, §6 CH-23과 단위)

**Files:**
- Create: `settlement/domain/ScheduleDay.java`, `ScheduleDayStatus.java`, `ChainStep.java`, `StepState.java`, `settlement/infrastructure/ScheduleDayRepository.java`, `ChainFactsReader.java`, `settlement/application/ChainRules.java`, `DayPlan.java`, `DayPlanner.java`, `ops/application/OpsSettlementScheduleService.java`, `ScheduleDayView.java`, `ScheduleDayDetailView.java`, `ScheduleDayPage.java`, `ops/api/OpsSettlementScheduleController.java`
- Modify: `settlement/application/SettlementProperties.java`, `ops/application/OpsErrorCode.java`, `ops/api/OpsErrorHandler.java`(`assignableTypes`), `OpsProblems.java`, `src/main/resources/application.yml`
- Test: `settlement/application/ChainRulesTest.java`, `DayPlannerTest.java`, `SettlementPropertiesTest.java`, `settlement/infrastructure/ScheduleDayRepositoryTest.java`, `ops/api/OpsSettlementScheduleApiTest.java`

**Interfaces:**
- Consumes: Task 3의 `downloaded_at`과 `LOADING` 행의 `reject_reason`, 4c의 `ClosePreconditionReader.unmet`, `CloseEvaluator.evaluate`, `SettlementRunRepository.findPrepared`.
- Produces:
  - `SettlementProperties.Schedule(boolean enabled, LocalDate startDate, Duration pollInterval, Duration startDelay, Duration submitWait, int lookbackDays, Duration retryMin, Duration retryMax, Duration lease)`(`settlement.schedule.*`), 구성 요소 `schedule`. 검증은 Global Constraints의 표다.
  - `ChainStep { SUBMIT, TRANSACTIONS, PAYOUTS, ACQUISITIONS }`(각각 `JobType jobType()`), `StepState { DONE, RUN, WAITING, WAIVED, BLOCKED }`.
  - `ChainRules`(순수 코드):

    ```java
    public record FileFacts(boolean loaded, boolean loadedFinal, boolean downloadedRejected, boolean stuckLoading) {}
    public record ProviderFacts(boolean submitSucceeded, boolean ledgerConfirmed, boolean closed,
            boolean earlierDayAwaitingSubmit, FileFacts transactions, FileFacts payouts, FileFacts acquisitions) {}
    public record StepView(ChainStep step, StepState state, String cause) {}
    public static List<StepView> steps(ProviderFacts facts, boolean submitDeadlinePassed)
    ```

    | 단계 | 판정(위에서부터 처음 맞는 것) |
    |---|---|
    | `SUBMIT` | `submitSucceeded && ledgerConfirmed` → `DONE` / `submitDeadlinePassed` → `WAIVED`(`SUBMIT_DEADLINE_PASSED`) / `RUN` |
    | `TRANSACTIONS` | `loaded` → `DONE` / `downloadedRejected` → `BLOCKED`(`REJECTED_FILE`) / `stuckLoading` → `BLOCKED`(`STUCK_LOADING_FILE`) / `RUN` |
    | `PAYOUTS` | `loaded && closed` → `DONE` / 막힘(위와 같은 두 경우) / `closed` → `RUN` / `SUBMIT`이 `RUN` → `WAITING`(`SUBMIT_PENDING`) / `earlierDayAwaitingSubmit` → `WAITING`(`EARLIER_DAY_SUBMIT_PENDING`) / `RUN` |
    | `ACQUISITIONS` | `loadedFinal` → `DONE` / 막힘(두 경우) / `PAYOUTS`가 `DONE`이 아님 → `WAITING`(`PAYOUTS_PENDING`) / `RUN` |

    `cause`는 표의 이름이거나 null이다.
  - `ChainFactsReader`(`JdbcTemplate`, 읽기만):
    - `boolean submitSucceeded(String provider, LocalDate businessDate)`: `SUBMIT_ACQUISITION`·scope·영업일이 같은 `SUCCEEDED` 실행이 있다.
    - `boolean ledgerConfirmed(String provider, Instant from, Instant to)`: `[from, to)`에 생긴 그 결제사의 카드 원장(`CardLedgerReader.findWithoutRequest`와 같은 조인·바이트 일치 조건) 가운데, 청구가 없거나 청구가 `CREATED`·`UNKNOWN`인 것이 하나도 없다. 원장이 없으면 참이다.
    - `boolean closed(String provider, LocalDate businessDate)`: `source_type = 'PAYOUTS'`, `source = provider`, `business_date >= businessDate`, `downloaded_at IS NOT NULL`인 파일이 있다(상태 무관).
    - `ChainRules.FileFacts fileFacts(SourceType type, String provider, LocalDate businessDate)`: `loaded`(그 영업일의 `LOADED` 파일), `loadedFinal`(그중 `FINAL`), `downloadedRejected`(그 영업일의 `REJECTED`이고 `downloaded_at`이 있는 파일), `stuckLoading`(그 종류·출처의 `LOADING`이고 `reject_reason`이 있는 파일. 영업일을 가리지 않는다).
  - `DayPlan`:

    ```java
    public record PreparedRun(long settlementRunId, LocalDate businessDate) {}
    public record DayPlan(LocalDate businessDate, Instant submitDeadline, boolean submitDeadlinePassed,
            SortedMap<String, List<ChainRules.StepView>> providers, Set<Unmet> unmet, PreparedRun prepared,
            int candidates, int included, int pendingAdjustments) {
        public boolean stepsFinished()   // 결제사마다 SUBMIT이 DONE·WAIVED이고 나머지 셋이 DONE
        public boolean reconcileNeeded() // !unmet.isEmpty()
        public boolean closeNeeded()     // prepared == null && unmet.isEmpty() && (included > 0 || pendingAdjustments > 0)
        public boolean done()            // prepared == null && stepsFinished() && unmet.isEmpty() && candidates == 0
    }
    ```

    `excluded`는 `candidates − included`다.
  - `DayPlanner`(`Clock`, `BusinessCalendar`, `Set<String> settlementProviders`, `Schedule`을 받는다):
    - 트랜잭션은 `@Transactional`이 아니라 생성자에서 만든 읽기 전용 `TransactionTemplate`(격리 수준은 기본 `REPEATABLE_READ`)으로 연다. `withSchedule`로 직접 만든 인스턴스에는 Spring 프록시가 없으므로, 애너테이션에 기대면 그 인스턴스의 `plan`이 한 스냅샷을 보지 못한다.
    - `SortedMap<String, List<StepView>> steps(LocalDate businessDate)`(읽기 전용 트랜잭션. 후보 평가를 하지 않는 가벼운 판정).
    - `DayPlan plan(LocalDate businessDate)`(**한** 읽기 전용 트랜잭션에서 `steps`, `findPrepared()`, `unmet`, 후보 평가를 읽는다. 미완료 회차가 있으면 후보 평가를 하지 않고 `candidates`·`included`·`pendingAdjustments`를 0으로 둔다 — `prepared != null`이면 `closeNeeded()`와 `done()`이 거짓이다).
    - `submitDeadline` = `calendar.endOf(businessDate) + submitWait`, `submitDeadlinePassed` = `지금 ≥ submitDeadline`.
    - `earlierDayAwaitingSubmit`: 영업일 D′를 `max(startDate, D − ⌈submitWait를 일로 올림⌉)`부터 `D − 1`까지 보아(`startDate`가 없으면 뒤의 값만), "D′의 기한이 지나지 않았고, D′의 ①이 끝나지 않았고(`submitSucceeded && ledgerConfirmed`가 아님), `closed(provider, D′)`가 아닌" 날이 하나라도 있으면 참이다.
    - `public DayPlanner withSchedule(Schedule schedule)`(협력자는 같고 설정만 다른 새 인스턴스. 테스트가 Spring 컨텍스트를 늘리지 않고 다른 설정을 쓰려는 것이며 운영 코드는 부르지 않는다).
  - `ScheduleDay`(읽기 전용 엔티티. 모든 컬럼이 `updatable = false`이고 변경 메서드가 없다): 접근자 `businessDate()`, `status()`, `attempts()`, `nextAttemptAt()`, `lastAttemptAt()`, `lastDetail()`, `openedAt()`, `finishedAt()`. 행은 아래 리포지토리의 조건부 문장으로만 쓴다. 주기 lease가 단계 도중에 만료되면 두 주기가 같은 행을 읽고 쓸 수 있으므로(설계 §5.4), 읽어 둔 엔티티를 고쳐 저장하면 늦게 온 주기가 `DONE`을 `OPEN`으로 되돌리거나 횟수를 덮어쓴다.
  - `ScheduleDayRepository`: 읽기 `List<ScheduleDay> findDue(Instant now)`(`OPEN`이고 `nextAttemptAt ≤ now`, 영업일 순), `List<LocalDate> findOpenDatesBefore(LocalDate businessDate)`, `boolean existsById(LocalDate)`, `Page<ScheduleDay> search(ScheduleDayStatus status, LocalDate from, LocalDate to, Pageable)`(영업일 내림차순). 쓰기는 모두 한 문장이고 바뀐 행 수(`int`, 0 또는 1)를 돌려준다(`@Modifying` 네이티브 쿼리, 호출마다 자기 트랜잭션. Spring Data JPA의 수정 쿼리는 `void`나 숫자만 돌려줄 수 있어 `boolean`으로 선언하면 실행 때 실패한다):
    - `int openIfAbsent(LocalDate businessDate, Instant now)`: `INSERT IGNORE`(`OPEN`, `attempts 0`, `next_attempt_at = now`). 이미 있으면 0.
    - `int retryLater(LocalDate businessDate, int seenAttempts, Instant now, Instant nextAttemptAt, String detail)`: `WHERE status = 'OPEN' AND attempts = seenAttempts`일 때만 `attempts = seenAttempts + 1`, 다음·마지막 시도 시각, `last_detail`.
    - `int lookAgainAt(LocalDate businessDate, int seenAttempts, Instant now, Instant nextAttemptAt)`: 같은 조건, `attempts`는 그대로.
    - `int finish(LocalDate businessDate, Instant now)`, `int expire(LocalDate businessDate, Instant now)`: `WHERE status = 'OPEN'`일 때만 `DONE`·`EXPIRED`와 `finished_at`. `finish`는 `last_attempt_at = now`, `last_detail = NULL`도 적는다(끝난 영업일에 앞선 시도의 실패 요약이 남지 않는다). `expire`는 `last_detail`을 그대로 둔다(왜 끝나지 못했는지가 남아야 한다).
    - 0은 다른 주기가 먼저 썼다는 뜻이고 호출자는 아무것도 하지 않는다.
  - 운영 API(`OpsSettlementScheduleController`, `/v1/ops/settlement/schedule`):
    - `GET /days?status=&from=&to=&page=&size=` → `ScheduleDayPage(List<ScheduleDayView> items, int page, int size, long totalElements)`. `ScheduleDayView(LocalDate businessDate, String status, int attempts, Instant nextAttemptAt, Instant lastAttemptAt, String lastDetail, Instant openedAt, Instant finishedAt)`.
    - `GET /days/{businessDate}` → `ScheduleDayDetailView(ScheduleDayView day, Instant submitDeadline, boolean submitDeadlinePassed, List<ProviderSteps> providers, List<String> unmet, PreparedRun prepared, int candidates, int included, int excluded, int pendingAdjustments)`, `ProviderSteps(String provider, List<Step> steps)`, `Step(String step, String state, String cause)`. 행이 없으면 404 `SCHEDULE_DAY_NOT_FOUND`. `DayPlanner.plan`을 그대로 쓴다.

- [ ] **Step 1: 실패 테스트**

```java
// ChainRulesTest — 표의 각 행
@Test void submitIsDoneOnlyWithSucceededRunAndConfirmedLedger() {}
@Test void unfinishedSubmitRunsBeforeDeadlineAndIsWaivedAfter() {}
@Test void transactionsAreBlockedByDownloadedRejectedOrStuckLoadingFile() {}
@Test void payoutsAreDoneOnlyWhenLoadedAndClosed() { /* loaded만(업로드) → RUN 또는 WAITING, DONE이 아니다 */ }
@Test void payoutsWaitForSubmitThenForEarlierDayUnlessAlreadyClosed() { /* closed면 SUBMIT이 RUN이어도 RUN */ }
@Test void blockedPayoutsWinOverWaiting() {}
@Test void acquisitionsNeedFinalAndWaitForPayouts() { /* PARTIAL만 loaded → DONE이 아니다. PARTIAL loaded + 내려받은 REJECTED → BLOCKED */ }
// DayPlannerTest — 통합. 사실을 작업 실행, SourceFileFixtures(파서 스파이), 게이트웨이 스파이로 만든다
@Test void submitFactsLookOnlyAtLedgerEntriesOfThatDay() { /* D의 원장이 모두 확정이면, D−1의 청구가 UNKNOWN으로 남아 있어도 D의 SUBMIT은 DONE */ }
@Test void deferredCancelEntryKeepsSubmitUnfinished() { /* 승인 청구가 UNKNOWN이라 취소 원장의 청구가 미뤄진 날 → RUN. 다시 실행해 취소 청구까지 확정되면 DONE */ }
@Test void dayWithoutLedgerStillNeedsOneSucceededSubmit() { /* CH-8의 판정: 원장 0건 → 실행 전 RUN, ① 한 번 성공 뒤 DONE */ }
@Test void uploadedPayoutIsLoadedButNotClosed() { /* CH-25: PAYOUTS 업로드 LOADED → closed 거짓, PAYOUTS는 DONE이 아니다. 내려받기 실행 뒤 DONE */ }
@Test void downloadedRejectedPayoutCountsAsClosedAndBlocks() { /* 닫혔고 BLOCKED(REJECTED_FILE). 고친 파일을 업로드해 LOADED가 되면 DONE */ }
@Test void laterDayDownloadClosesEarlierDay() {}
@Test void uploadedRejectedFileDoesNotBlock() { /* CH-18': downloaded_at 없는 REJECTED → RUN */ }
@Test void stuckLoadingBlocksEveryDayOfThatSourceUntilRevalidated() { /* CH-18'': D와 D+1의 TRANSACTIONS가 BLOCKED(STUCK_LOADING_FILE). 재검증으로 REJECTED(업로드한 파일)가 되면 둘 다 RUN */ }
@Test void interruptedLoadingWithoutReasonDoesNotBlock() {}
@Test void earlierDayAwaitingSubmitHoldsLaterPayouts() { /* CH-21: withSchedule(submit-wait 48h). D의 ①이 미완(기한 전)이면 D+1의 PAYOUTS가 WAITING(EARLIER_DAY_SUBMIT_PENDING). CH-26: D의 지급 예정을 업로드해도 그대로. D가 닫히면 풀린다 */ }
@Test void submitDeadlineIsExclusiveAtTheExactInstant() { /* Review Focus 4 */ }
@Test void planReadsUnmetAndCandidateCounts() { /* 대사 전: unmet에 NO_RECONCILE_OF_DATE, reconcileNeeded. 대사 뒤: closeNeeded, candidates 2·included 2. 마감 뒤: done */ }
@Test void planOfInstanceMadeByWithScheduleReadsOneSnapshot() { /* withSchedule로 만든 인스턴스의 plan을 CloseEvaluator 스파이의 evaluate 진입에서 멈춘다(그 전에 findPrepared는 이미 읽혔다). 그동안 다른 스레드가 회차를 준비해 커밋한다. 풀면 그 plan은 prepared가 null이고 후보도 준비 전의 값이다(한 스냅샷). 다음 plan은 prepared를 본다. plan 안의 읽는 순서는 findPrepared가 먼저다 */ }
@Test void preparedRunMakesPlanNeitherCloseNeededNorDone() { /* 항목을 모두 커밋하고 확정 직전에 중단한 회차 → prepared가 채워지고 candidates 0인데 done() 거짓, closeNeeded() 거짓 */ }
// SettlementPropertiesTest
@Test void scheduleSettingsAreValidated() { /* CH-23: enabled인데 start-date 없음, submit-wait ≤ start-delay, submit-wait 48h·lookback-days 1, retry-min > retry-max, lookback-days 0 → 예외. 기본값과 꺼진 스케줄(start-date 없음)은 통과 */ }
// ScheduleDayRepositoryTest
@Test void openingTwiceCreatesOneRow() { /* 두 번째 openIfAbsent는 0, 행 하나, opened_at은 처음 값 */ }
@Test void finishedOrExpiredDayIgnoresLaterWrites() { /* finish 뒤의 retryLater·lookAgainAt·expire·finish가 모두 0이고 행이 그대로다 */ }
@Test void staleAttemptCountIsIgnored() { /* seenAttempts 0으로 retryLater 두 번 → 둘째는 0, attempts 1 */ }
// OpsSettlementScheduleApiTest
@Test void listsDaysAndShowsDerivedStepsForOneDay() { /* SQL로 넣은 OPEN 행 → 목록과 상세. 상세의 단계가 DayPlanner와 같다. 아무것도 쓰지 않는다(행·실행 기록 그대로) */ }
@Test void unknownDayIs404AndEmptyScheduleIsEmptyList() {}
@Test void scheduleDayQueriesRejectMalformedParameters() { /* Review Focus 4 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*ChainRulesTest' --tests '*DayPlannerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `DayPlanner.plan`의 트랜잭션 격리 수준은 기본(`REPEATABLE_READ`)이어야 `findPrepared()`와 후보 평가가 같은 스냅샷을 본다(`READ_COMMITTED`로 바꾸지 않는다). `CloseEvaluator.evaluate`는 `@Transactional(readOnly = true)`라 바깥 트랜잭션에 합류한다. `application.yml`에 `settlement.schedule.*`를 주석과 함께 더한다(`start-date`는 주석 처리한 예시).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "일별 체인의 단계 판정과 영업일 조회 API".

---

### Task 7: 주기 — 영업일 행, 시도와 간격, 미완료 회차, lease (설계 §5.1, §5.2 "행을 여는 규칙", §5.3 "끝나지 않았을 때"·"바쁨"·"미완료 회차"·"이어 가기는 그 회차만 이어 간다"·"주기 도중에 미완료 회차가 생겼을 때"·"실패의 뜻", §5.4, §6 CH-1\~CH-22·CH-24\~CH-26)

**Files:**
- Create: `settlement/infrastructure/ScheduleStateRepository.java`, `settlement/batch/DailyChainWorker.java`, `SettlementScheduler.java`, `SettlementSchedulingConfig.java`
- Modify: `settlement/application/JobRequest.java`(상수), `SettlementHooks.java`, `settlement/batch/CloseSettlementJob.java`
- Test: `settlement/batch/DailyChainWorkerTest.java`, `CloseSettlementJobTest.java`, `SettlementSchedulerTest.java`, `SettlementSchedulerIntegrationTest.java`, `src/test/java/com/paymentlab/support/PrematurePayoutWatch.java`(신규 지원 코드)

**Interfaces:**
- Consumes: Task 6의 `DayPlanner`·`DayPlan`·`ScheduleDay`·`ScheduleDayRepository`, Task 4의 `startCheck`, Task 1의 `RunFailureCode`, Task 2의 `TestGatewayFaults`.
- Produces:
  - `JobRequest.SCHEDULER = "system:scheduler"`.
  - `SettlementHooks`: `void afterPreparedRunRead(long settlementRunId)`(주기의 1단계가 회차를 읽은 직후), `void beforeChainStep(LocalDate businessDate, String scope, JobType type)`(주기가 단계의 작업을 부르기 직전. ⑤⑥의 scope는 `*`), `void beforeChainDayPlan(LocalDate businessDate)`(주기가 `planner.plan(D)`를 읽기 직전마다. 한 영업일의 시도에서 최대 세 번이다).
  - `CloseSettlementJob.resume(long settlementRunId, LocalDate businessDate, String triggeredBy, String reason) -> Optional<JobRunSummary>`: 읽었던 회차가 더는 그 `PREPARED` 회차가 아니면 시작하지 않고 `Optional.empty()`를 돌려준다. 실행 기록이 남지 않고 새 회차를 준비하지 않는다. 세 경우를 모두 빈 값으로 돌려준다. (가) 미완료 회차가 없다 → `startCheck`에서 `findPrepared()`가 비어 있다. (나) 같은 영업일의 다른 회차다 → `startCheck`에서 ID가 다르다. (다) 다른 영업일의 회차다 → 실행기의 미완료 회차 검사가 `startCheck`보다 먼저 `SettlementCloseInProgressException`을 던지므로 `resume`이 그 예외를 잡아 빈 값으로 바꾼다(이 호출의 영업일은 읽었던 회차의 영업일이므로, 그 예외는 읽었던 회차가 사라지고 다른 영업일의 회차가 생겼다는 뜻뿐이다). `SettlementJobRunningException`은 그대로 나간다. 확인을 통과하면 기존 `run`의 이어 가기 경로와 같다.
  - `ScheduleStateRepository`(`JdbcTemplate`, 호출마다 짧은 트랜잭션): `boolean acquireLease(String owner, Instant now, Instant until)`(`lease_until`이 비었거나 `≤ now`이거나 소유자가 자신일 때만 갱신), `void extendLease(String owner, Instant until)`, `void releaseLease(String owner)`(자신의 것일 때만 비운다), `Optional<Instant> resumeNextAt(long settlementRunId)`(저장된 `resume_settlement_run_id`가 그 회차일 때만 값이 있다. 다른 회차의 실패는 이 회차를 미루지 않는다), `Instant recordResumeFailure(long settlementRunId, Instant now, Duration retryMin, Duration retryMax)`(한 트랜잭션에서 행을 잠가, 저장된 회차가 다르면 횟수를 0에서 다시 세고, `resume_attempts`를 1 올리고 `resume_next_at = now + 간격(올린 횟수)`와 회차 ID를 적은 뒤 그 시각을 돌려준다), `void clearResumeFailures(long settlementRunId)`(저장된 회차가 그 회차일 때만 회차 ID NULL, 횟수 0, 다음 시각 NULL). `recordResumeFailure`는 같은 트랜잭션에서 지금의 `PREPARED` 회차가 그 `settlementRunId`인지 확인하고, 아니면 아무것도 쓰지 않고 `now`를 돌려준다(주기 lease가 만료돼 늦게 온 주기가, 그 사이 포기된 회차의 실패로 새 회차의 상태를 덮어쓰지 못한다). 무조건 지우는 메서드는 두지 않는다. 상태가 회차 ID로 묶여 있어, 없어진 회차의 값이 남아 있어도 다른 회차에 적용되지 않는다(설계의 "회차가 없어지면 횟수를 0으로 되돌린다"를 이렇게 채운다).
  - `DailyChainWorker.runOnce(String owner) -> TickResult`(`Propagation.NEVER`), `record TickResult(boolean leased, int daysAttempted, int jobsStarted)`. `public DailyChainWorker withSchedule(Schedule schedule)`(테스트용. `DayPlanner.withSchedule`로 만든 판정기를 쓰는 새 인스턴스). 알고리즘:
    1. `acquireLease`(`until = now + schedule.lease()`). 실패하면 `TickResult(false, 0, 0)`. 아래 전체를 `try/finally`로 감싸 끝에서 `releaseLease`. 작업을 부르기 직전마다 `extendLease`.
    2. **미완료 회차**: `findPrepared()`가 있으면 `hooks.afterPreparedRunRead(id)` → `resumeNextAt(id)`가 지금보다 뒤면 주기를 끝낸다 → `closeJob.resume(id, 그 영업일, SCHEDULER, "일별 체인: 미완료 회차 " + id + " 이어 가기")`. `SettlementJobRunningException`이면 그냥 주기를 끝낸다. 그 밖의 예외면 `recordResumeFailure(id, now, retryMin, retryMax)` 뒤 주기를 끝낸다. 값이 든 `Optional`(그 회차를 확정했다)이면 `clearResumeFailures(id)` 뒤 다음으로 간다. 빈 `Optional`(그 회차가 사라졌다)이면 아무것도 지우지 않고 다음으로 간다. 처음부터 회차가 없을 때도 재시도 상태를 건드리지 않는다.
    3. **행 관리**: 오늘 영업일을 T라 하면 구간은 `[max(startDate, T − lookbackDays), T − 1]`. 구간의 영업일 가운데 `calendar.endOf(D) + startDelay ≤ now`이고 행이 없는 날에 `openIfAbsent`. `findOpenDatesBefore(구간의 시작)`의 영업일은 `expire`하고, 1이 돌아온 것만 WARN 로그를 남긴다. `startDate`가 없으면(스케줄이 꺼진 채 직접 불린 경우) 행을 열지 않는다.
    4. **시도**: `findDue(now)`의 영업일을 순서대로. 행에서 읽은 `attempts`를 `seen`으로 기억하고, 아래의 행 쓰기는 모두 Task 6의 조건부 문장(`seen`을 넘긴다)이다. 0이 돌아오면 다른 주기가 그 영업일을 이미 처리한 것이므로 로그 없이 넘어간다. 영업일 D마다:
       - 결제사를 이름 순으로, `ChainStep` 순서로: 단계 직전에 `planner.steps(D)`를 다시 읽어 그 결제사·단계가 `RUN`일 때만 `hooks.beforeChainStep` 뒤 작업을 부른다(`SubmitAcquisitionJob.run(D, P, SCHEDULER, 사유)`, `ImportSourceFileJob.run(type, D, P, SCHEDULER, 사유)`). 사유는 `"일별 체인 " + D`이고, `PAYOUTS`를 부를 때 그 결제사의 `SUBMIT`이 `WAIVED`면 `"일별 체인 " + D + ": 청구 미완, 기한 경과"`이며 WARN 로그를 남긴다.
       - **`plan`을 읽을 때마다**(아래 세 번 모두) `plan.prepared() != null`이면 `lookAgainAt(D, seen, now, now)` 뒤 **주기를 끝낸다**. `attempts`를 올리지 않는다. 마지막 판정에서 `retryLater`로 가는 것은 `prepared`가 없을 때뿐이다(방금 실행한 ⑥이 남긴 회차는 아래의 별도 경로가 먼저 잡는다).
       - `plan = planner.plan(D)`. 주기는 `plan`을 읽기 직전마다 `hooks.beforeChainDayPlan(D)`를 부른다.
       - `plan.reconcileNeeded()`면 `ReconcileJob.run(D, SCHEDULER, 사유)` 뒤 `plan`을 다시 읽는다(미완료 회차 확인 포함).
       - `plan.closeNeeded()`면 `CloseSettlementJob.run(D, SCHEDULER, 사유)`. 결과를 다음 순서로 가린다.
         - 시작하지 못했다(`SettlementJobRunningException`, `SettlementCloseInProgressException`): 아래 5의 바쁨 규칙이 **먼저**다. `attempts`를 올리지 않고 이어 가기의 실패도 적지 않는다(그 사이 사람이 마감을 시작해 회차를 준비했더라도, 시작도 못 한 ⑥을 실패로 세지 않는다).
         - 시작했고 예외로 끝났으며 `findPrepared()`가 영업일 D의 회차다(이 ⑥이 준비만 하고 실패했다. 마감은 다른 모든 작업과 배타이므로 이 실행이 도는 동안 다른 실행이 회차를 만들 수 없다): `retryLater(D, seen, now, now + 간격(seen + 1), detail)`, `recordResumeFailure(그 회차의 ID, now, retryMin, retryMax)`(그 회차의 첫 실패라 다음 시각은 `now + retryMin`), **주기를 끝낸다**.
         - 그 밖에 `findPrepared()`가 있다(이 ⑥은 끝났고 그 뒤에 다른 실행이 만든 회차다): `lookAgainAt(D, seen, now, now)` 뒤 **주기를 끝낸다**. `attempts`도 이어 가기의 실패도 건드리지 않는다.
         - 회차가 없다: `plan`을 다시 읽는다.
       - 끝: `plan.done()`이면 `finish(D, now)`. 아니면 `retryLater(D, seen, now, now + 간격(seen + 1), detail)`.
    5. **예외**(4의 작업 호출마다): `SettlementJobRunningException` → 그 영업일의 시도를 멈추고 `lookAgainAt(D, seen, now, now)`, 다음 영업일로. `SettlementCloseInProgressException` → `lookAgainAt(D, seen, now, now)` 뒤 주기를 끝낸다. 그 밖의 `RuntimeException` → WARN 로그(예외 클래스 이름과 `RunFailureCode.of(e)`만), 그 단계의 실패 코드를 `detail`에 쓸 수 있게 기억하고 다음 단계로 간다.
    - 간격(n) = `min(retryMin × 2^(n−1), retryMax)`(넘침 없이 계산한다).
    - `detail`(1000자 이내): 결제사별로 `DONE`이 아닌 단계를 `P:STEP=STATE(cause)!실패코드`로 `,`로 잇고 결제사는 `;`로 잇는다. 이어서 `;unmet=이름,…`, `;excluded=n`, `;prepared=회차ID`. 넘치면 뒤에서부터 버린다. 외부 ID·금액 없음.
  - `SettlementScheduler`: Spring의 `@Scheduled`를 쓰지 않는다. 전용 단일 데몬 스레드의 `ScheduledExecutorService`에 `scheduleWithFixedDelay(주기, pollInterval, pollInterval)`로 `worker.runOnce(owner)`를 건다. 그래서 간격이 앞 주기가 **끝난** 시각부터 재지고(설계 5.10), 주기가 겹치지 않으며, 공용 스케줄 스레드를 한 번도 쓰지 않는다. 주기에서 난 모든 `Throwable`을 잡아 로그만 남긴다(`scheduleWithFixedDelay`는 예외가 나가면 뒤의 실행을 멈춘다). `owner`는 인스턴스마다 UUID 문자열이다(`RecoveryScheduler`와 같다). 빈이 만들어질 때 시작하고, 내려갈 때는 `shutdown()`으로 다음 주기만 막고 돌던 주기를 기다리지도 끊지도 않는다(`shutdownNow`의 인터럽트로 도는 작업의 트랜잭션을 깨지 않는다. 데몬 스레드라 JVM 종료를 막지 않는다). 생성자 `SettlementScheduler(DailyChainWorker worker, Duration pollInterval)`.
  - `SettlementSchedulingConfig`: `@ConditionalOnProperty(name = "settlement.schedule.enabled", havingValue = "true")`일 때만 `SettlementScheduler` 빈을 만든다(`RecoverySchedulingConfig`와 같은 구성). `DailyChainWorker`는 항상 있다.

- [ ] **Step 1: 실패 테스트**

```java
// DailyChainWorkerTest extends RecoveryScenarios — @TestPropertySource: settlement.schedule.start-date=2026-12-16, settlement.close.chunk-size=1.
// @MockitoSpyBean SettlementHooks, SettlementGateway. 준비는 CloseSettlementJobTest의 S-3(A: PDF 예시, B: 80,000원 한 건)을 따르되 작업은 실행하지 않는다.
// @BeforeEach: PrematurePayoutWatch를 hooks.beforeChainStep에 건다. @AfterEach: ExpectedSnapshot.assertStoredHashesMatch, 결제·포인트 행 불변, watch.assertNoViolation()
@Test void oneTickRunsTheWholeDayInOrderAndFinishes() { /* CH-1: 실행 기록의 id 순서가 ①A ②A ③A ④A ①B ②B ③B ④B ⑤ ⑥, 실행자 모두 system:scheduler. D의 1회차 CLOSED, 해시 = 기대 해시. 행 DONE */ }
@Test void secondTickAfterDoneStartsNothing() { /* CH-2 */ }
@Test void dayRowOpensExactlyAtEndPlusStartDelay() { /* CH-3, Review Focus 4: 영업일이 끝나기 전·start-delay 1마이크로초 전에는 행도 실행도 없다. 정확히 그 시각에는 연다 */ }
@Test void failingSubmitOfOneProviderDoesNotStopTheOtherNorReconcileAndClose() { /* CH-4의 격리: B의 청구를 neverReaches로 막는다. 이 클래스는 halt가 기본값 5라 ①B는 SUCCEEDED(unknown 1)이고 끝나지 않은 것이다. ②B 실행, ③B·④B 미실행, A는 ④까지, ⑤⑥ 실행, 1회차에 A만. 행 OPEN, last_detail에 "B:" 와 PAYOUTS=WAITING(SUBMIT_PENDING). 설계 CH-4의 FAILED 경로(halt = 1)는 Task 8의 인수 테스트가 본다 */ }
@Test void recoveredProviderIsConfirmedInTheNextRevision() { /* CH-5: heal 뒤 다음 시도 시각 뒤의 주기 → ①B ③B ④B ⑤ ⑥, 2회차에 B. 1회차의 항목·행·해시 그대로. 행 DONE이고 last_detail이 NULL이다(CH-4에서 적힌 B의 대기 사유가 지워졌다) */ }
@Test void retriesBackOffAndNothingRunsBeforeTheNextAttempt() { /* CH-6: 다음 시도 시각 전의 주기는 실행 기록을 늘리지 않는다. 연속 시도의 간격이 1m, 2m, 4m … 이고 1h를 넘지 않는다 */ }
@Test void neverAcceptedRequestHoldsPayoutsUntilDeadlineThenShowsUpLate() { /* CH-7: neverReaches 한 건. 기한 전 주기들: ①B SUCCEEDED·unknown 1, ③B 없음. 기한 뒤: D의 ①B를 더 부르지 않고 ③B(사유에 "기한 경과")·④B. heal 뒤 D+1의 주기: ①B가 접수시키고, 대사 뒤 ACQUISITION_LATE OPEN, 그 건이 든 그룹은 OPEN_ISSUE로 제외 */ }
@Test void acceptedRequestWithLostResponseIsNotLateAfterDeadline() { /* CH-7': losesResponseAfterAccepting. 기한 전후는 CH-7과 같다. heal 뒤 다시 보내면 매입 영업일이 D 그대로, ACQUISITION_LATE 없음, 그 건이 D의 그룹에 있다 */ }
@Test void providerWithoutLedgerEntriesStillSubmitsOnceAndLoadsEmptyFiles() { /* CH-8: ①A 한 번(created 0), ②③④A 적재, SOURCE_FILE_MISSING 없음 */ }
@Test void catchUpOfLaterStepsFinishesThreeDaysInOrder() { /* CH-9: ①만 날마다 제때 수동 실행. D+3의 주기 한 번 → 영업일 순서로 처리, 스케줄의 ① 실행 없음, 날마다 회차 CLOSED, 세 행 DONE, ACQUISITION_LATE 없음 */ }
@Test void catchUpOfEverythingLeavesLateGroupForManualClose() { /* CH-9': 아무것도 실행하지 않음. D·D+1의 ① 없음(WAIVED), D+2의 ①이 세 날의 원장으로 청구를 만든다. D·D+1은 회차 없이 DONE. D+2는 ACQUISITION_LATE OPEN·그룹 제외·행 OPEN. 수동 종결 뒤의 주기가 D+2의 회차를 확정하고 DONE */ }
@Test void dayFallingOutOfLookbackExpires() { /* CH-10: withSchedule(lookback-days 2, submit-wait 24h). CH-4의 상태에서 D+4로 → D의 행 EXPIRED, D를 영업일로 한 새 실행 없음. 구간 안의 날은 처리된다 */ }
@Test void daysBeforeStartDateAreNeverOpened() { /* CH-11: withSchedule(start-date D+1). D는 ①~⑥을 수동으로 끝냄. D+2의 주기 → D의 행 없음, 스케줄이 D를 영업일로 실행한 것 없음, D+1은 CH-1처럼 */ }
@Test void manuallyRunStepsAreNotRepeated() { /* CH-12: ①~⑤ 수동(내려받기 작업으로) → 주기는 ⑥만 */ }
@Test void interruptedCloseIsResumedAndOtherDaysContinue() { /* CH-13: ⑥의 첫 청크 뒤 중단, lease 경과 → 주기가 회차를 이어 가 CLOSED(해시 = 기대 해시), 같은 주기에서 D+1의 단계도 실행 */ }
@Test void failingResumeBacksOffAndNeverAborts() { /* CH-14: 이어 가기가 계속 예외 → 간격 규칙대로만 재시도, 회차 PREPARED, ABORTED 없음 */ }
@Test void backoffOfAnAbortedRunDoesNotDelayTheNextPreparedRun() { /* 회차 R의 이어 가기가 여러 번 실패해 다음 시각이 한참 뒤다. 주기가 돌기 전에 운영자가 R을 포기하고 다른 회차 S를 준비(중단)한다 → 다음 주기가 S를 기다리지 않고 바로 이어 간다. S가 실패하면 횟수는 1부터다 */ }
@Test void lateTickForAnAbortedRunCannotWipeOrOverwriteTheNewRunsBackoff() { /* 주기 A가 R을 읽고 afterPreparedRunRead에서 멈춘다. lease를 과거로 돌리고 R을 포기한 뒤 S를 준비(중단)한다. 주기 B가 S의 이어 가기에 실패해 S의 다음 시각이 저장된다. A를 푼다 → resume(R)은 빈 값이고 S의 재시도 상태(회차 ID·횟수·다음 시각)가 그대로다. recordResumeFailure(R, …)를 직접 불러도 그대로다 */ }
@Test void closeLeavingPreparedRunEndsTheTickWithoutChargingLaterDays() { /* CH-14': D와 D+1이 함께 열림. D의 ⑥이 준비 커밋 뒤 실패 → D+1을 영업일로 한 실행 없음, D+1의 attempts 0. 다음 시도 시각 전의 주기는 이어 가기를 시도하지 않는다. 뒤의 주기가 CLOSED로 만들고 같은 주기에서 D+1 처리 */ }
@Test void closeThatCouldNotStartIsBusyEvenIfAPreparedRunNowExists() { /* 주기가 closeNeeded를 확인한 뒤 ⑥을 부르기 직전(beforeChainStep, CLOSE_SETTLEMENT)에 사람이 같은 영업일의 마감을 시작해 준비 뒤 훅에서 멈춘다(RUNNING·PREPARED) → 주기의 ⑥은 SettlementJobRunningException. D의 attempts 그대로, resume_attempts 0, resume_settlement_run_id NULL. 사람의 마감을 풀면 CLOSED */ }
@Test void manuallyInterruptedCloseIsResumedOrEndsTheTickWhenFoundMidway() { /* CH-14'': 사람이 실행한 마감이 준비 뒤 FAILED → 1단계가 이어 간다. beforeChainStep 훅에서 그런 회차를 만들면(주기 도중) 단계 시작이 SETTLEMENT_CLOSE_IN_PROGRESS → attempts 그대로, 주기 끝 */ }
@Test void preparedRunAppearingAfterTheScheduledCloseDoesNotChargeAnAttempt() { /* D와 D+1이 함께 열려 있고 D의 일부 그룹은 이슈로 제외된다(⑥ 뒤에도 끝나지 않는 날). 스케줄의 ⑥이 정상으로 끝난 뒤 마지막 plan을 읽기 직전(D에 대한 beforeChainDayPlan의 세 번째 호출)에 사람이 D+1의 마감을 준비해 중단한다 → D의 attempts 그대로, 행 OPEN, 주기가 거기서 끝난다(D+1을 영업일로 한 스케줄의 실행 없음). 다음 주기가 그 회차를 이어 간다 */ }
@Test void preparedRunWithAllItemsCommittedDoesNotFinishTheDay() { /* CH-14''': 첫 beforeChainDayPlan 호출에서 수동 마감을 확정 직전까지 진행시켜 PREPARED·후보 0을 만든다 → 그 주기는 D를 DONE으로 바꾸지 않고 attempts를 올리지 않은 채 끝난다. 회차를 포기한 뒤의 주기가 ⑥을 실행해 확정하고 DONE */ }
@Test void resumeOfAbortedRunStartsNothingOutsideTheWindow() { /* CH-14'''': EXPIRED인 D의 회차 R. afterPreparedRunRead 훅에서 R을 포기 → 실행 기록이 늘지 않고 D에 새 PREPARED·CLOSED 회차가 없다. start-date 이전의 영업일로도 같다. 포기하지 않으면 R이 CLOSED */ }
@Test void manualIssueCloseIsPickedUpAtTheNextAttempt() { /* CH-15: B의 지급 예정을 변조해 PAYOUT_GROSS_MISMATCH OPEN → 1회차에 A만, 행 OPEN, 그동안의 주기는 실행 기록을 만들지 않는다. 수동 종결 뒤 다음 시도 시각 뒤의 주기 → ⑥만 실행, 2회차에 B, DONE */ }
@Test void uploadedDepositTriggersReconcileForAnOpenDay() { /* CH-16 */ }
@Test void pendingAdjustmentEntersTheNextDaysRun() { /* CH-17 */ }
@Test void rejectedPayoutFileBlocksInsteadOfRetrying() { /* CH-18: ③B는 한 번만. ④B 없음. 실행 기록의 failure_detail에 영업일·MERCHANT_MISMATCH·파일 ID. 주기 여러 번(시계를 옮겨)에도 ③B 실행 수 1 */ }
@Test void uploadedRejectedFileDoesNotStopTheDownload() { /* CH-18' */ }
@Test void stuckLoadingFileBlocksUntilRevalidated() { /* CH-18'': ②B 한 번(FAILED·SOURCE_FILE_REJECTED), 뒤 영업일의 ②B도 실행되지 않는다. 재검증 뒤의 주기에서 ②B가 Mock의 파일을 LOADED로 */ }
@Test void rejectionIsRememberedEvenWhenTheRunFailedForAnotherReason() { /* CH-18''': D+1의 적재에서 D 파일은 미수신(스파이), D+1 파일은 거부 → 실행의 코드는 SETTLEMENT_SOURCE_UNAVAILABLE인데 D+1의 그 단계는 BLOCKED가 되어 다시 실행되지 않는다 */ }
@Test void busyStepIsNotCountedAsAnAttempt() { /* CH-19: 대사가 수동으로 실행 중(훅) → attempts 0, next_attempt_at 지금. 대사가 끝난 뒤의 주기가 이어 간다 */ }
@Test void concurrentTicksNeverDuplicateOrReorder() { /* CH-20: 다른 owner 둘이 동시에 → 한쪽은 leased false. lease_until을 SQL로 과거로 돌려 둘 다 돌게 해도 청구·레코드·이슈·회차·항목이 CH-1과 같고, 영업일 행은 하나이며 DONE, PrematurePayoutWatch에 위반이 없다 */ }
@Test void lateTickCannotReopenOrOverwriteADayAnotherTickFinished() { /* 주기 A가 beforeChainStep에서 멈춘 동안 lease를 과거로 돌려 주기 B가 그 영업일을 끝낸다(DONE). A를 풀면 A의 retryLater·lookAgainAt·finish는 모두 무시되고 행은 DONE·attempts 그대로, finished_at은 B가 쓴 값이다 */ }
@Test void laterDayPayoutsWaitForEarlierDaySubmit() { /* CH-21: withSchedule(submit-wait 48h) */ }
@Test void uploadedPayoutIsDownloadedAnywayAndDoesNotLiftEarlierDayProtection() { /* CH-25·CH-26 */ }
@Test void operatorNamedSchedulerIsDistinguishedFromTheSchedule() { /* CH-24: triggered_by가 scheduler와 system:scheduler로 각각 남는다 */ }
@Test void tickReleasesLeaseAfterUnexpectedFailure() { /* Review Focus 5: beforeChainDayPlan 훅이 예외를 던진다(작업 호출이 아니라서 잡히지 않는다) → runOnce가 그 예외를 던져도 lease_owner가 비어 있고, 훅을 되돌린 다음 runOnce가 leased true로 그 영업일을 끝낸다 */ }
@Test void dayWithLedgerOnOnlyOneProviderStillReconcilesAndFinishes() { /* Review Focus 5: B에만 원장이 있는 날 → A는 ① 한 번과 빈 파일, ⑤⑥ 실행, 회차에 B의 그룹만, DONE. 두 결제사 모두 원장이 없는 날 → 회차 없이 DONE */ }
// CloseSettlementJobTest
@Test void resumeContinuesOnlyTheGivenPreparedRun() { /* 그 회차 → CLOSED. 포기된 회차·없는 ID → Optional.empty, 실행 기록과 회차가 늘지 않는다 */ }
@Test void resumeOfRunReplacedBySameDayRunIsEmpty() { /* R을 포기하고 같은 영업일의 새 회차 S를 준비(중단) → resume(R) 빈 값, S는 PREPARED 그대로이고 실행 기록이 늘지 않는다 */ }
@Test void resumeOfRunReplacedByOtherDayRunIsEmptyNotAFailure() { /* R(D)을 포기하고 D+1의 회차 S를 준비(중단) → resume(R, D)가 예외가 아니라 빈 값. 주기에서는 이어 가기 실패로 세지 않는다(resume_attempts 0) */ }
// SettlementSchedulerTest — 워커를 대역으로 둔 단위 테스트
@Test void nextTickStartsOnlyAfterTheIntervalFromTheEndOfThePreviousOne() { /* 간격 300ms, 첫 runOnce를 래치로 1초쯤 붙잡았다 푼다 → 붙잡힌 동안 runOnce는 한 번뿐이고, 둘째 시작 시각 − 첫째 종료 시각 ≥ 300ms(System.nanoTime으로 잰다. 고정 sleep 없이 호출 횟수를 폴링한다) */ }
@Test void failingTickDoesNotStopLaterTicks() { /* 첫 runOnce가 RuntimeException, 둘째가 Error를 던져도 셋째가 불린다 */ }
@Test void shutdownDoesNotWaitForARunningTick() { /* runOnce가 래치에서 멈춘 채 destroy → 바로 돌아온다 */ }
@Test void schedulerBeanExistsOnlyWhenEnabled() { /* ApplicationContextRunner: enabled=false면 빈 없음, true(start-date 있음)면 있음 */ }
// SettlementSchedulerIntegrationTest extends IntegrationTest — @DirtiesContext(classMode = AFTER_CLASS)(RecoverySchedulerTest와 같은 이유다. 컨텍스트가 캐시에 남으면 켜 둔 스케줄러가 뒤 테스트의 공유 DB에 행과 실행 기록을 만든다), @TestPropertySource(properties = {"settlement.schedule.enabled=true", "settlement.schedule.start-date=2026-12-16", "settlement.schedule.poll-interval=200ms", "payment.recovery.enabled=true", "payment.recovery.poll-interval=200ms"}), @MockitoSpyBean SettlementHooks, RecoveryWorker
@Test void sharedSchedulerKeepsRunningRecoveryWhileATickIsHeld() { /* CH-22: 실제 스케줄러가 시작한 주기를 hooks.beforeChainStep에서 래치로 멈춘다(영업일 하나가 열리도록 시계를 옮겨 둔다). 멈춰 있는 동안 RecoveryWorker.runOnce의 호출 수가 계속 는다(상한 5초 폴링으로 두 번 이상 늘어남을 본다). @AfterEach가 래치를 풀고, 훅을 '아무 단계도 실행하지 않게 예외를 던지는' 것으로 바꾼 뒤 돌던 주기가 끝나기를(주기 lease가 비기를) 기다린다. 그래야 컨텍스트가 닫히기 전에 다음 주기가 공유 DB를 건드리지 않는다 */ }
```

`PrematurePayoutWatch`(설계 6장 공통 검사. `src/test/.../support`): `@BeforeEach`에서 `hooks.beforeChainStep`에 걸어, 주기가 `IMPORT_PAYOUTS(D, P)`를 부르려는 **그 순간의** 사실을 판정 코드(`DayPlanner`·`ChainFactsReader`)를 쓰지 않고 SQL로 직접 읽어 위반을 모은다. `@AfterEach`가 위반이 없는지 단언한다. 시각이 아니라 그 순간의 상태를 보므로 테스트 시계가 멈춰 있어도 성립한다. 위반은 다음을 모두 채울 때다.
- P의 D가 닫혀 있지 않다(`PAYOUTS`·출처 P·영업일 ≥ D이고 `downloaded_at`이 있는 파일이 없다).
- 그리고 다음 가운데 하나다. (가) D의 ①이 끝나지 않았는데(영업일 D의 `SUCCEEDED` `SUBMIT_ACQUISITION`이 없거나, D 구간의 P 카드 원장 가운데 청구가 없거나 `CREATED`·`UNKNOWN`인 것이 있다) D의 기한(`D의 끝 + submit-wait`)도 지나지 않았다. (나) `start-date` 이후이고 D보다 앞선 영업일 가운데, 기한이 지나지 않았고 ①이 끝나지 않았고 닫히지 않은 날이 있다.

`submit-wait`와 `start-date`는 그 테스트가 쓰는 `Schedule`의 값을 넘겨받는다. 예외로 두는 테스트는 없다(이미 닫힌 날의 ③은 첫 조건에서 빠진다. CH-25는 업로드만 있어 닫히지 않은 날이므로 검사 대상이다).

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*DailyChainWorkerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 주기는 영업일 행과 lease를 쓰는 짧은 트랜잭션(`TransactionTemplate`) 말고는 트랜잭션을 열지 않는다. 단계의 끝남을 작업의 반환값이나 예외로 판단하는 분기가 없어야 한다(다음 `planner.steps`·`plan`이 판단한다).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS. 스케줄은 기본이 꺼짐이므로 기존 테스트가 달라지면 안 된다.
- [ ] **Step 5: 커밋** — "일별 체인의 주기: 영업일 행, 재시도 간격, 미완료 회차 이어 가기, 주기 lease".

---

### Task 8: 인수 테스트와 문서 (설계 §6, §8, §9)

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/SettlementScheduleAcceptanceTest.java`
- Modify: `docs/spec/decisions.md`, `README.md`, `src/main/resources/application.yml`(주석 다듬기)

**Interfaces:**
- Consumes: 앞의 모든 Task. 운영 명령과 조회는 운영 API(MockMvc)로, 주기는 `DailyChainWorker.runOnce`로 실행하고 결과는 DB 행과 조회 API로 확인한다. `SettlementAcceptanceTest`의 도우미(결제, `nextDay`, 업로드, 이슈 조회)를 같은 이름으로 둔다.
- Produces(도우미): `tick()`(`worker.runOnce("test")`), `tickAfterBackoff()`(그 영업일 행의 `next_attempt_at` 뒤로 시계를 옮기고 `tick()`), `scheduleDay(LocalDate)`(`GET /schedule/days/{date}`의 본문), `schedulerRuns(String jobType)`(`GET /job-runs?triggeredBy=system:scheduler`), `revalidate(long fileId)`, `closeIssue(long issueId)`.

- [ ] **Step 1: 인수 테스트**

```java
// @TestPropertySource: settlement.schedule.start-date=2026-12-16, settlement.submit.halt-after-unresponsive=1, settlement.close.chunk-size=1
@Test void ch1_scheduleRunsTheDayAndClosesWithExpectedHash() { /* CH-1을 API로 확인: GET /closes에 D의 1회차 CLOSED·기대 해시, GET /schedule/days/{D} DONE, GET /job-runs?triggeredBy=system:scheduler에 10건 */ }
@Test void ch4ch5_unresponsiveProviderIsIsolatedThenCaughtUp() { /* CH-4(halt = 1): ①B FAILED·SETTLEMENT_PROVIDER_UNRESPONSIVE, 1회차에 A만, GET /schedule/days/{D}에 B의 SUBMIT=RUN·PAYOUTS=WAITING. CH-5: heal 뒤 tickAfterBackoff → 2회차에 B, DONE */ }
@Test void ch9prime_backlogSurfacesLateAcquisitionAndNeedsManualClose() { /* CH-9' 전체: 수동 종결은 POST /issues/{id}/close */ }
@Test void ch15_manualCloseLeadsToNextRevisionWithoutAnyJobCall() { /* CH-15: 사람이 한 일은 이슈 종결 하나뿐 */ }
@Test void ch18rv8_rejectedPayoutIsUnblockedByRevalidation() { /* CH-18 → RV-8: rejectWhen(PAYOUTS, B, D, MERCHANT_MISMATCH)인 채 주기 → ③B가 실제로 내려받아(Mock의 D가 닫힌다) 거부되고, 그 뒤의 주기들은 ③B·④B를 실행하지 않는다. GET /schedule/days/{D}에 PAYOUTS=BLOCKED(REJECTED_FILE). acceptAgain 뒤 POST /source-files/{id}/revalidate → 다음 주기에서 ③B 없이 ④B(최종본) → ⑤ → ⑥, 2회차에 B */ }
@Test void as1_asyncJobThroughApiWhileScheduleIsOff() { /* 스케줄을 돌리지 않고 async ①~⑥을 API로 차례로(각각 GET /job-runs/{id}가 SUCCEEDED가 될 때까지 폴링) → S-3과 같은 회차·해시 */ }
```

- [ ] **Step 2: 실패 확인 뒤 통과** — `./gradlew --offline :test --tests '*SettlementScheduleAcceptanceTest'`. 실패가 구현 결함이면 해당 Task의 코드를 고치고 그 Task의 테스트를 더한다. 설계와 어긋나면 멈추고 보고한다.
- [ ] **Step 3: 결정 기록** — `docs/spec/decisions.md`에 "Phase 4d 스케줄·비동기 실행 결정 (2026-12-25)" 절을 설계 8장의 항목대로 쓴다. 사용자 결정 넷(4.1\~4.4), 작성자가 정한 것(4.5·4.6의 표), 5.3의 판정표와 실행 조건 전문, 닫힘의 근거, 막힘의 두 경우, 미완료 회차의 두 규칙, "HTTP 응답 코드" 표에 새 코드 일곱 개와 202, 4a·4b·4c 절의 "알려진 한계"·"이월" 가운데 4d가 푼 것에 표시, 고친 4a\~4c 테스트 목록(각 Task 커밋 본문에서 모은다), 설계 9장의 이월과 한계, Codex 리뷰 결과(설계서 3회 FAIL·기각 0건·3회차 수정 4건 미검증). "설계서에 없던 것을 구현하며 정한 것"에 이 계획이 정한 것을 적는다: 실패 상세의 형식(`date= reason= file= phase=`)과 255자 처리, `Unknown.noResponse`로 무응답을 가리는 것, 시작 확인(`startCheck`)을 실행기에 둔 것, 재검증의 감사 로그를 실행이 끝난 뒤 그 실행이 돌려준 전후 상태로 남기고 대상을 판정했으면 상태가 같아도 남기는 것, 이어 가기의 재시도 상태를 회차별로 두는 것(`resume_settlement_run_id`), 스케줄러가 Spring의 `@Scheduled`가 아니라 전용 실행기의 고정 지연을 쓰는 것, `async`를 필드 전용 역직렬화기로 엄격하게 받는 것, `chk_settlement_job_run_failure`, 판정의 이름(`StepState`와 `cause`), `last_detail`의 형식, 바쁨일 때 `next_attempt_at`을 지금으로 두는 것, ⑥ 뒤에 남은 회차의 첫 재시도 간격을 `retry-min`으로 둔 것, 비동기 실행기가 종료 때 기다리지 않는 것, 스케줄이 꺼져 있고 `start-date`가 없으면 `runOnce`가 행을 열지 않는 것.
- [ ] **Step 4: README** — "정산 대사" 절의 머리말을 4d까지로 고치고 다음을 더한다: 스케줄을 켜는 법과 `start-date`, 켠 뒤 사람이 할 일(입금 업로드, 이슈 조사와 수동 종결, 조정, 막힌 파일의 재검증), `GET /schedule/days`·`/schedule/days/{date}`로 멈춘 까닭을 보는 법과 상태·원인 이름 표, `EXPIRED`가 된 영업일을 `POST /jobs`로 처리하는 절차, 하루 넘게 밀린 청구가 `ACQUISITION_LATE`로 드러난다는 것, 비동기 요청과 결과 확인의 `curl` 예시(`leaseExpired`의 뜻 포함), 재검증 예시와 `GET /source-files`, 실행 기록의 `failureCode`·`failureDetail` 읽는 법, 새 설정 표, 새 응답 코드. "스케줄 실행은 없고 운영 API로만 실행한다"와 "작업은 요청 스레드에서 동기로 실행된다. … 비동기·스케줄 실행은 4d다"의 문구를 고친다.
- [ ] **Step 5: 전체 확인** — `./gradlew --offline :mock-gateway:test --rerun :test --rerun` 전체 PASS. `build/test-results/test/*.xml`과 `mock-gateway/build/test-results/test/*.xml`의 `tests`·`failures`·`errors` 합계를 적는다.
- [ ] **Step 6: 커밋** — "Phase 4d 인수 테스트와 결정 기록·README".
