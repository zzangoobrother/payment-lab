# Phase 4a 매입 청구·원천 적재·승인·매입 대사 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Mock 결제사에 매입 접수와 거래 내역·매입 결과 파일을 만들고, 앱이 카드 원장 한 줄마다 매입 청구를 한 번 보내고 두 파일을 적재해 승인·매입 대사 이슈를 남기도록 구현해 T09의 승인·매입 부분을 검증한다.

**Architecture:** 정산은 `com.paymentlab.settlement`가 소유하고 결제·포인트 테이블은 네이티브 SQL로 읽기만 한다. 청구는 `acquisition_request` 행이 전송 상태를 갖고(트랜잭션 밖 호출, 같은 요청 ID 재전송으로 확정), 적재와 대사는 유일 키로 멱등하게 다시 돈다. 모든 작업은 `settlement_job_run` 한 종류로 배타·이력·소유를 관리한다. 대사 판정은 DB 없이 검증할 수 있는 순수 규칙(`*Rules.judge`)으로 두고, 규칙이 낸 유형별 판정을 `IssueRecorder`가 반영한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Spring Data JPA(Hibernate 7), `JdbcTemplate`, `RestClient`(JDK HttpClient), Testcontainers, JUnit 5, AssertJ, MockMvc, `MockRestServiceServer`.

**Spec:** `docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md` (범위 축소판, 커밋 `d595ebf`). 각 Task는 표시한 절을 함께 읽는다. 이 설계서는 Codex 리뷰에서 PASS를 받지 못했다. 구현 중 설계와 코드가 어긋나거나 설계가 판정을 정하지 않은 경우를 만나면 추측하지 말고 Task를 멈추고 보고한다.

## Global Constraints

- 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 커밋 메시지 끝에는 작성 세션이 지정한 `Co-Authored-By` 트레일러를 붙인다.
- 패키지 의존: `settlement` → `gateway.port`, `shared`만 import한다. `payment`·`point`·`recovery`·`order`·`ops`를 import하지 않는다. `payment`·`point`·`recovery`·`gateway`는 `settlement`를 import하지 않는다. `ops` → `settlement` 허용. Task 3의 `SettlementDependencyTest`가 지킨다.
- settlement는 `payment*`, `point_*`, `orders`, `recovery_task`, `idempotency_request`, `ops_audit_log`에 쓰지 않는다. 읽기는 `settlement.infrastructure`의 `JdbcTemplate` 네이티브 SQL로만 한다.
- 외부 호출(청구 전송, 파일 내려받기) 중 트랜잭션·행 잠금을 잡지 않는다.
- 잠금 순서: `settlement_job_lock` → `settlement_job_run` → 그 밖의 settlement 행. settlement 트랜잭션은 결제·포인트 행을 잠그지 않는다(일반 읽기만).
- 실행 중의 모든 쓰기 트랜잭션은 맨 앞에서 `RunGuard.requireOwned(run)`을 부르고(소유 확인, lease 연장), `run.counters()`를 올렸다면 커밋 직전에 `RunGuard.saveProgress(run)`을 부른다(Task 4). 예외 없음. 처리한 행과 그 건수가 같은 트랜잭션으로 커밋된다.
- 금액: 엔티티, 판정 입력(`*Facts`), `Verdict`의 금액은 `Money`다. CSV·HTTP·SQL 경계에서만 `long`으로 주고받는다. 부호가 있는 차이(`difference`)만 `long`이다.
- 영업일: `settlement.business-zone`(기본 `Asia/Seoul`). 영업일 D = `[D 00:00, D+1 00:00)`. "오늘" = `Clock`의 현재 시각이 속한 영업일. Mock은 `mockpg.business-zone`(기본 `Asia/Seoul`).
- 기한: 매입 기한 = 원장 영업일 + `settlement.acquisition-due-days`(기본 1). 그 밖의 대기 = 기준 영업일 + `settlement.pending-due-days`(기본 1). 오늘 > 기한이면 경과.
- 청구 `request_id` = `ACQ-` + `payment_entry.id`. 가맹점 ID = `settlement.merchant-id`(기본 `M001`).
- CSV: UTF-8(BOM 없음), 줄바꿈 `\n`, 쉼표, RFC 4180 인용. 머리행 `HEADER,{type},{source},{businessDate}`(항목 4개), 꼬리행 `TRAILER,{rowCount},{amountSum}`. 금액은 양의 정수, 시각은 UTC ISO-8601, 날짜는 `YYYY-MM-DD`.
- 이슈 유일 키 (`stage`, `source_ref`, `issue_type`). `source_ref`는 구성 요소를 `:`로 잇고 요소 안의 `%`→`%25`, `:`→`%3A`. 이슈 행은 지우지 않는다.
- 판정 규칙이 어떤 유형을 평가하지 않았으면 그 유형의 열린 이슈를 건드리지 않는다. 존재 여부·기한을 보는 유형(`NOT_ACQUIRED`, `INTERNAL_MISSING`, `EXTERNAL_MISSING`, `SOURCE_FILE_MISSING`)은 항상 평가한다.
- 응답 코드: 배타 409 `SETTLEMENT_JOB_RUNNING`, 원천 내려받기 실패 502 `SETTLEMENT_SOURCE_UNAVAILABLE`, 파일 거부 400 `SOURCE_FILE_REJECTED`, 이슈 없음 404 `ISSUE_NOT_FOUND`.
- 청구 전송·파일 내려받기는 승인용 Circuit Breaker·Bulkhead를 거치지 않고 회로 집계에 넣지 않는다. POST 자동 재전송 없음.
- 로그에 금액·외부 거래 ID·운영 토큰·파일 본문을 남기지 않는다.
- 시각은 DATETIME(6)·UTC, 저장 전 `truncatedTo(MICROS)`. 테스트에서 `Timestamp.from` 금지, UTC `LocalDateTime` 사용.
- 테스트 대기는 조건 폴링(상한 5초), 고정 sleep 금지. 시각은 `TestTime`으로 앱과 Mock을 함께 옮긴다. 빌드는 `./gradlew --offline`. 앱 테스트는 `:test`, Mock 테스트는 `:mock-gateway:test`.
- 중단·경합을 만드는 테스트는 기존 `CancelHooks`와 같은 방식의 no-op 훅 빈(`SettlementHooks`)을 스파이로 바꿔 쓴다. 운영 코드에 장애 주입 분기를 넣지 않는다.
- 기존 승인·취소 API 계약과 기존 테스트는 바뀌지 않는다.

## Review Focus

1. 꼬리행 합계가 `long` 범위를 넘거나, 금액이 0·음수·소수·지수 표기인 행 → 파일 전체 거부, 레코드 0건. → Task 7 `rejectsNonPositiveOrNonIntegerAmounts`, `rejectsAmountSumOverflow`.
2. BOM이 붙은 파일, `\r\n` 줄바꿈 파일, 마지막 줄바꿈이 없는 파일 → 앞의 둘은 거부, 마지막은 정상 파일과 같게 받는다. → Task 7 `rejectsBomAndCrlf`, `acceptsMissingFinalNewline`.
3. Mock이 200으로 다른 `requestId`·알 수 없는 `status`·`ACCEPTED`인데 `rejectCode`가 있는 본문을 돌려줌 → `UNKNOWN`(확정하지 않는다). → Task 6 `contractViolatingBodyIsUnknown`.
4. 설정에 없는 결제사 이름으로 작업·업로드 요청 → 400, `settlement_job_run`·`import_file` 0건. → Task 13 `unknownProviderIs400WithoutRows`.
5. `settlement.import.max-file-bytes`를 넘는 업로드·내려받기, 빈 본문 업로드 → 400(초과는 `SOURCE_FILE_REJECTED`·`TOO_LARGE`), `import_file` 0건. → Task 13 `oversizedOrEmptyUploadIs400`, `oversizedDownloadIs400NotBadGateway`, Task 9 `oversizedDownloadIsRejectedWithoutImportFile`.

---

### Task 1: Mock 매입 접수 (설계 §5.3 청구 접수, 매입 영업일)

**Files:**
- Create: `mock-gateway/src/main/resources/db/migration/V3__mock_acquisition.sql`, `mock-gateway/src/main/java/com/mockpg/AcquisitionStore.java`, `AcquisitionController.java`, `MockBusinessDays.java`
- Modify: `mock-gateway/src/main/resources/application.yml`(`mockpg.business-zone: ${MOCKPG_BUSINESS_ZONE:Asia/Seoul}`), `AdminController.java`(stats에 `acquisitionCalls`, `acquisitionAcceptedCount`), `ResetAdminController.java`(매입 기록 비우기)
- Test: `mock-gateway/src/test/java/com/mockpg/AcquisitionControllerTest.java`

**Interfaces:**
- Produces:
  - `POST /v1/acquisitions` 본문 `{requestId, kind, originalExtTxId, cancelExtTxId, amount, merchantId, businessDate}` → 200 `{requestId, status, rejectCode, acquisitionDate}`. `status`는 `ACCEPTED`|`REJECTED`, `rejectCode`는 거절일 때만, `acquisitionDate`(`YYYY-MM-DD`)는 접수일 때만(Mock이 정한 매입 영업일). 재전송 응답은 처음과 같은 값이다.
  - 거절 코드: `ALREADY_CANCELED`, `ORIGINAL_NOT_FOUND`, `AMOUNT_MISMATCH`, `ALREADY_ACQUIRED`, `PURCHASE_NOT_FOUND`, `CANCEL_NOT_FOUND`, `ALREADY_REFUNDED`. 판정 순서는 설계 §5.3 표의 위에서 아래.
  - 400: `requestId` 공백·64자 초과, `kind`가 두 값이 아님, `amount ≤ 0`, `originalExtTxId` 공백, `REFUND`인데 `cancelExtTxId` 없음, `PURCHASE`인데 `cancelExtTxId` 있음, `merchantId` 공백·32자 초과, `businessDate` 형식 오류.
  - 같은 `requestId`·같은 내용(위 6개 필드) → 처음 응답 재생. 다른 내용 → 409 `{"code":"REQUEST_ID_CONFLICT"}`.
  - `mock_acquisition`(`request_id` PK bin, `kind`, `original_ext_tx_id` bin, `cancel_ext_tx_id` bin NULL, `amount`, `merchant_id`, `requested_business_date DATE`, `status`, `reject_code`, `acquisition_date DATE NULL`, `result_status VARCHAR(16) NULL`(`ACQUIRED`|`REJECTED`|`NONE`), `external_acquisition_id VARCHAR(64) NULL`, `accepted_at DATETIME(6)`). 생성 컬럼 유일 키 둘: `purchase_original`(= `kind='PURCHASE' AND status='ACCEPTED'`일 때 `original_ext_tx_id`), `refund_cancel`(= `kind='REFUND' AND status='ACCEPTED'`일 때 `cancel_ext_tx_id`).
  - 매입 영업일: `acquisition_date = max(requested_business_date, MockBusinessDays.dateOf(clock.now()) − 1일)`. ACCEPTED일 때만 채우고 `result_status = 'ACQUIRED'`, `external_acquisition_id = providerId + "-ACQ-" + UUID`. 재전송은 저장된 행을 그대로 돌려준다.
  - `MockBusinessDays`: `LocalDate dateOf(Instant)`, `Instant startOf(LocalDate)`, `Instant endOf(LocalDate)`(다음 날 00:00).
  - 접수 판정은 원승인 행(`mock_authorization`)을 `FOR UPDATE`로 잠근 뒤 한다(기존 `CancellationStore`와 같은 방식). 원승인이 없으면 잠글 행이 없으므로 유일 키 위반을 재생·거절로 해석한다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void purchaseOfApprovedAuthorizationIsAccepted() { /* 200 ACCEPTED, mock_acquisition 1행, result_status ACQUIRED */ }
@Test void purchaseRejectCodes() { /* 취소된 원승인 ALREADY_CANCELED / 없는 원승인 ORIGINAL_NOT_FOUND / 금액 다름 AMOUNT_MISMATCH / 다른 requestId로 재매입 ALREADY_ACQUIRED */ }
@Test void refundAcceptedOnlyForCanceledCancellationOfSameOriginal() { /* ACCEPTED / 매입 없음 PURCHASE_NOT_FOUND / 다른 원승인의 취소 CANCEL_NOT_FOUND / 금액 다름 / 두 번째 requestId ALREADY_REFUNDED */ }
@Test void sameRequestIdReplaysAndDifferentContentIs409() { /* 재생 응답 동일, 행 1개, acquisition_date 불변 */ }
@Test void invalidRequestsAre400() { /* 위 400 조건 각각 */ }
@Test void concurrentPurchasesWithDifferentRequestIdsAcceptOne() { /* 2건 동시 → ACCEPTED 1, REJECTED(ALREADY_ACQUIRED) 1 */ }
@Test void concurrentRefundsWithDifferentRequestIdsAcceptOne() {}
@Test void acquisitionDateIsRequestedDateWhenOnTime() { /* 시계 D+1, businessDate D → D */ }
@Test void lateFirstAcceptanceMovesToPreviousMockDay() { /* 시계 D+2, businessDate D → D+1 */ }
@Test void resendOnLaterDayReturnsSameAcquisitionDate() { /* Q-11: D+1에 접수(응답 acquisitionDate D) → 시계 D+3에 재전송 → 응답도 D, DB도 D */ }
@Test void resetClearsAcquisitionsAndStatsCountThem() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :mock-gateway:test --tests '*AcquisitionControllerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `./gradlew --offline :mock-gateway:test` 전체 PASS(기존 승인·취소 테스트 회귀 없음).
- [ ] **Step 5: 커밋** — "Mock 매입 접수와 매입 영업일 규칙".

---

### Task 2: Mock 파일 내보내기와 매입 장애 주입 (설계 §5.3 파일 내보내기·장애 주입, §5.5 형식)

**Files:**
- Create: `mock-gateway/src/main/java/com/mockpg/SettlementFileController.java`, `SettlementCsv.java`, `AcquisitionFaults.java`, `AcquisitionFaultAdminController.java`
- Modify: `AcquisitionStore.java`(접수 시 장애 적용), `AcquisitionController.java`(`DELAY_RESPONSE` 지연), `ResetAdminController.java`(장애 비우기)
- Test: `SettlementFileControllerTest.java`, `SettlementCsvTest.java`, `AcquisitionFaultTest.java`, 기존 `FaultInjectionDisabledTest.java`에 새 경로 추가

**Interfaces:**
- Consumes: Task 1의 `mock_acquisition`, `MockBusinessDays`.
- Produces:
  - `GET /v1/settlement-files/{type}?businessDate=YYYY-MM-DD`, `type` ∈ `transactions`|`acquisitions` → 200 `text/csv;charset=UTF-8`. 다른 `type` 404, 날짜 형식 오류 400, `businessDate ≥ MockBusinessDays.dateOf(clock.now())`면 409 `{"code":"BUSINESS_DATE_NOT_ENDED"}`.
  - 머리행 `HEADER,TRANSACTIONS|ACQUISITIONS,{providerId},{businessDate}`. 컬럼 이름 행: 거래 내역 `kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt`, 매입 결과 `externalAcquisitionId,requestId,kind,amount,status,rejectCode,acquiredAt,acquisitionDate`. 꼬리행 `TRAILER,{rowCount},{amountSum}`.
  - 거래 내역: `mock_authorization`의 APPROVED 중 `created_at`이 영업일 구간인 행(`AUTH`, `merchantRequestId = request_id`), `mock_cancellation`의 CANCELED 중 `updated_at`이 영업일 구간인 행(`CANCEL`, `merchantRequestId = cancel_request_id`, `extTxId = cancel_ext_tx_id`, `originalExtTxId = original_ext_tx_id`). 정렬 `occurredAt`, `extTxId`.
  - 매입 결과: `acquisition_date`가 그날이고 `result_status`가 `ACQUIRED`|`REJECTED`인 행. `acquiredAt = accepted_at`. 정렬 `externalAcquisitionId`. 같은 기록이면 항상 같은 바이트.
  - `SettlementCsv.field(String) -> String`: 쉼표·큰따옴표·`\r`·`\n`이 들어 있으면 큰따옴표로 감싸고 큰따옴표는 두 번.
  - `POST /admin/acquisition-faults` 본문 `{requestId, action, value}`(`mockpg.admin.fault-injection-enabled=true`일 때만 등록). `action` ∈ `DELAY_RESPONSE`(`value` = 밀리초 0\~60000), `DROP`, `REJECT`, `DELAY`(`value` = 일 1\~30). 그 `requestId`의 첫 접수에 한 번 적용된다.
  - 효과: `DROP` → `result_status = 'NONE'`. `REJECT` → `result_status = 'REJECTED'`, 파일의 `rejectCode = TEST_REJECT`. `DELAY` → `acquisition_date`에 N일 더함. `DELAY_RESPONSE` → 기록을 커밋한 뒤 응답을 지연. 네 경우 모두 접수 응답은 ACCEPTED다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void transactionsFileListsApprovedAndCanceledOfThatDay() { /* 23:59:59.999999 KST는 D, 00:00:00 KST는 D+1 */ }
@Test void acquisitionsFileListsResultsByAcquisitionDate() {}
@Test void emptyDayReturnsHeaderAndTrailerOnly() { /* TRAILER,0,0 */ }
@Test void unfinishedBusinessDateIs409() {}
@Test void sameRecordsProduceSameBytes() {}
@Test void resendOnLaterDayDoesNotChangeAcquisitionFiles() { /* Q-11: 재전송 전후로 D와 D+2 파일의 바이트가 같다 */ }
@Test void fieldsWithCommaQuoteNewlineAreQuoted() { /* requestId = a,"b\nc 로 승인 → 파일에서 복원 가능한 한 필드 */ }
@Test void dropFaultAcceptsButEmitsNoResult() {}
@Test void rejectFaultEmitsRejectedResult() {}
@Test void delayFaultMovesAcquisitionDate() {}
@Test void delayResponseCommitsBeforeResponding() { /* 응답 대기 중 DB에 행이 있다(폴링) */ }
@Test void faultApiIsAbsentWhenDisabled() { /* 404 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :mock-gateway:test --tests '*SettlementFile*' --tests '*SettlementCsv*' --tests '*AcquisitionFault*'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :mock-gateway:test` 전체 PASS.
- [ ] **Step 5: 커밋** — "Mock 거래 내역·매입 결과 파일과 매입 장애 주입".

---

### Task 3: V9 스키마, 영업일, 설정, 테스트 기반 (설계 §3, §5.2, §5.4, §5.10)

**Files:**
- Create: `src/main/resources/db/migration/V9__settlement.sql`
- Create (`com.paymentlab.settlement`): `domain/BusinessCalendar.java`, `application/SettlementProperties.java`, `application/SettlementConfig.java`, `application/SettlementHooks.java`
- Modify: `src/main/resources/application.yml`(`settlement:` 기본값 블록), `shared/logging/SqlFailureSummary.java`(새 제약 이름), `src/test/java/com/paymentlab/support/IntegrationTest.java`(`TABLES_IN_DELETE_ORDER` 맨 앞에 `reconciliation_issue`, `acquisition_record`, `provider_transaction_record`, `import_file`, `acquisition_request`, `settlement_job_run`), `support/MockGatewayClient.java`
- Create (test support): `support/CsvTamper.java`, `support/LedgerSnapshot.java`
- Test: `settlement/infrastructure/SettlementSchemaTest.java`, `settlement/domain/BusinessCalendarTest.java`, `settlement/application/SettlementPropertiesTest.java`, `settlement/SettlementDependencyTest.java`

**Interfaces:**
- Produces:
  - V9 테이블 7개(아래). 문자열 식별자 컬럼은 `CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`.

```sql
settlement_job_lock (id TINYINT PK, CHECK (id = 1))            -- 시드 1행. 작업 시작을 직렬화한다
settlement_job_run  (id, job_type VARCHAR(32), business_date DATE, scope VARCHAR(64), status VARCHAR(16),
                     lease_until DATETIME(6), triggered_by VARCHAR(64), reason VARCHAR(200), summary VARCHAR(1000) NULL,
                     started_at, finished_at NULL, INDEX idx_settlement_job_run_status (status),
                     INDEX idx_settlement_job_run_type_started (job_type, started_at))
acquisition_request (id, request_id VARCHAR(64) UK uk_acquisition_request_request_id,
                     payment_entry_id BIGINT UK uk_acquisition_request_entry, FK fk_acquisition_request_entry → payment_entry(id),
                     kind VARCHAR(16), provider VARCHAR(16), merchant_id VARCHAR(32), amount BIGINT CHECK chk_acquisition_request_amount (> 0),
                     status VARCHAR(16), reject_code VARCHAR(64) NULL, business_date DATE, submit_count INT, submitted_at NULL,
                     version, created_at, updated_at,
                     INDEX idx_acquisition_request_provider_status (provider, status, business_date),
                     INDEX idx_acquisition_request_updated_at (updated_at), INDEX idx_acquisition_request_business_date (business_date))
import_file         (id, source_type VARCHAR(16), source VARCHAR(64), business_date DATE, content_hash CHAR(64), content LONGBLOB,
                     row_count INT, inserted_count INT, duplicate_count INT, conflict_count INT,
                     status VARCHAR(16), reject_reason VARCHAR(64) NULL, imported_by VARCHAR(64),
                     created_at, completed_at NULL, reconciled_at NULL,
                     UK uk_import_file_hash (source_type, source, business_date, content_hash),
                     INDEX idx_import_file_status (status, reconciled_at))
provider_transaction_record (id, provider VARCHAR(16), kind VARCHAR(8), ext_tx_id VARCHAR(64), merchant_request_id VARCHAR(64),
                     original_ext_tx_id VARCHAR(64) NULL, amount CHECK chk_provider_transaction_amount (> 0), occurred_at, business_date DATE,
                     import_file_id FK fk_provider_transaction_file, line_no INT,
                     UK uk_provider_transaction (provider, kind, ext_tx_id),
                     INDEX idx_provider_transaction_request (provider, kind, merchant_request_id))
acquisition_record  (id, provider VARCHAR(16), external_acquisition_id VARCHAR(64), request_id VARCHAR(64), kind VARCHAR(16),
                     amount CHECK chk_acquisition_record_amount (> 0), status VARCHAR(16), reject_code VARCHAR(64) NULL, acquired_at,
                     business_date DATE, preceded_submission BOOLEAN, import_file_id FK fk_acquisition_record_file, line_no INT,
                     UK uk_acquisition_record (provider, external_acquisition_id),
                     INDEX idx_acquisition_record_request (provider, request_id))
reconciliation_issue (id, stage VARCHAR(16), source_ref VARCHAR(400), issue_type VARCHAR(40), status VARCHAR(16),
                     expected_amount BIGINT NULL, actual_amount BIGINT NULL, difference BIGINT NULL, provider VARCHAR(16) NULL,
                     payment_id BIGINT NULL, business_date DATE, detail VARCHAR(500) NULL, first_seen_at, last_seen_at,
                     resolved_at NULL, resolution_ref VARCHAR(400) NULL, version,
                     UK uk_reconciliation_issue (stage, source_ref, issue_type),
                     INDEX idx_reconciliation_issue_status (status, stage))
```

  - `BusinessCalendar(ZoneId zone)`: `LocalDate dateOf(Instant)`, `Instant startOf(LocalDate)`, `Instant endOf(LocalDate)`(다음 날 시작, 구간은 끝 미포함), `LocalDate today(Clock)`.
  - `record SettlementProperties(ZoneId businessZone, String merchantId, int acquisitionDueDays, int pendingDueDays, Import importFile, Job job)` (`@ConfigurationProperties("settlement")`, `import`는 예약어라 YAML 키 `import`를 `@Name("import")`로 묶는다). `record Import(int chunkSize, DataSize maxFileBytes)`, `record Job(Duration lease)`. 기본값은 설계 §5.10. 기동 실패 조건: `merchantId` 공백·32자 초과, `acquisitionDueDays < 0`, `pendingDueDays < 0`, `chunkSize < 1`, `maxFileBytes ≤ 0`, `lease`가 0 이하.
  - `SettlementConfig`: `@EnableConfigurationProperties`, `BusinessCalendar` 빈.
  - `SettlementHooks`(`@Component`, 모두 빈 메서드): `afterSubmitCommitted(long requestRowId)`, `afterSubmitResponse(long requestRowId)`, `afterChunkCommitted(long importFileId, int chunkIndex)`, `beforeIssueWrite(long runId)`.
  - `MockGatewayClient` 추가: `int submitAcquisition(String requestId, String kind, String originalExtTxId, String cancelExtTxId, long amount, String merchantId, LocalDate businessDate)`(상태 코드), `void armAcquisitionFault(String requestId, String action, long value)`, `byte[] settlementFile(String type, LocalDate businessDate)`, `Stats`에 `acquisitionCalls`, `acquisitionAcceptedCount`.
  - `CsvTamper.of(byte[] file)`: `removeRow(Predicate<List<String>>)`, `replace(Predicate<List<String>>, UnaryOperator<List<String>>)`, `addRow(List<String>)`, `header(UnaryOperator<List<String>>)`, `byte[] build()`(꼬리행의 행 수·합계를 다시 계산). 금액 컬럼 위치는 컬럼 이름 행의 `amount`에서 찾는다.
  - `LedgerSnapshot.take(JdbcTemplate) -> LedgerSnapshot`: `payment`, `payment_leg`, `payment_attempt`, `payment_entry`, `orders`, `recovery_task`, `point_account`, `point_lot`, `point_ledger`, `point_reservation`, `point_reservation_lot` 각 테이블의 전체 행을 기본 키 순으로 읽은 값(`point_account`는 `member_id`, 나머지는 `id`). `assertUnchangedSince(LedgerSnapshot before)`.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementSchemaTest
@Test void acquisitionRequestIsUniquePerEntryAndRequestId() {}
@Test void identifiersAreCaseSensitive() { /* ext_tx_id 'abc'와 'ABC'는 다른 행 (I-6의 스키마 쪽) */ }
@Test void jobLockHasExactlyOneRow() {}
@Test void issueKeyIsUnique() {}
// BusinessCalendarTest
@Test void boundaryInstantsFallOnExpectedDays() { /* 2026-12-23T14:59:59.999999Z → 12-23, 15:00:00Z → 12-24 (Asia/Seoul) */ }
// SettlementPropertiesTest
@Test void defaultsMatchDesign() {}  @Test void invalidValuesFailStartup() {}
// SettlementDependencyTest
@Test void settlementImportsOnlyGatewayPortAndShared() { /* src/main/java/com/paymentlab/settlement 아래 import 문 검사 */ }
@Test void onlyOpsImportsSettlement() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementSchemaTest' --tests '*BusinessCalendarTest' --tests '*SettlementPropertiesTest' --tests '*SettlementDependencyTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `SqlFailureSummary` 허용 목록 대조 테스트가 요구하는 제약 이름을 모두 더한다.
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `./gradlew --offline :test` 전체 PASS(V9가 기존 테스트를 깨지 않는다).
- [ ] **Step 5: 커밋** — "정산 스키마(V9), 영업일 계산, 설정과 테스트 기반".

---

### Task 4: 실행 기록과 배타 (설계 §5.8)

**Files:**
- Create (`settlement.domain`): `SettlementJobRun.java`, `JobType.java`, `JobRunStatus.java`
- Create (`settlement.infrastructure`): `SettlementJobRunRepository.java`
- Create (`settlement.application`): `SettlementJobRunner.java`, `RunGuard.java`, `JobRequest.java`, `RunContext.java`, `JobRunSummary.java`, `SettlementJobRunningException.java`, `RunLostException.java`
- Test: `settlement/application/SettlementJobRunnerTest.java`

**Interfaces:**
- Produces:
  - `enum JobType { SUBMIT_ACQUISITION, IMPORT_TRANSACTIONS, IMPORT_ACQUISITIONS, RECONCILE }`, `enum JobRunStatus { RUNNING, SUCCEEDED, FAILED, ABANDONED }`.
  - `record JobRequest(JobType type, LocalDate businessDate, String scope, String triggeredBy, String reason)` — `scope`는 결제사 이름, `RECONCILE`은 `"*"`.
  - `record RunContext(long runId, JobRequest request, RunCounters counters)`. `RunCounters`: `void add(String key, long n)`, `Map<String, Long> snapshot()`(스레드 안전, 키 삽입 순서 유지).
  - `record JobRunSummary(long runId, JobType jobType, LocalDate businessDate, String scope, JobRunStatus status, Map<String, Long> counts)`.
  - `SettlementJobRunner.run(JobRequest request, Consumer<RunContext> body) -> JobRunSummary`와 `run(JobRequest request, Consumer<RunContext> body, Consumer<RunContext> onSuccessInFinishTx) -> JobRunSummary` (`Propagation.NEVER`). 본문은 처리 건수를 `run.counters().add`로 쌓는다.
    1. 시작 트랜잭션: `settlement_job_lock`의 행을 `FOR UPDATE` → `RUNNING`이면서 `lease_until ≤ now`인 행을 `ABANDONED`로(각 행을 잠근 뒤, `finished_at = now`. `summary`는 마지막으로 적힌 값 그대로) → 남은 `RUNNING` 중 충돌이 있으면 `SettlementJobRunningException` → `RUNNING` 행 삽입(`lease_until = now + settlement.job.lease`).
    2. 충돌 규칙: 기존 행이 `RECONCILE`이거나, 새 요청이 `RECONCILE`이거나, `job_type`과 `scope`가 둘 다 같으면 충돌(영업일은 보지 않는다).
    3. 트랜잭션 밖에서 `body` 실행.
    4. 종료 트랜잭션: `RunGuard.requireOwned` → `onSuccessInFinishTx`(있으면) → `SUCCEEDED`, `finished_at`, 요약 기록. 세 가지가 한 트랜잭션이므로 "완료 표시는 됐는데 실행은 성공이 아닌" 상태가 없다. `body`나 `onSuccessInFinishTx`가 예외를 던지면 그 트랜잭션은 롤백하고, 새 트랜잭션에서 `FAILED`·`finished_at`만 기록한 뒤 예외를 다시 던진다. 이때 `summary`는 건드리지 않는다. 메모리의 `RunCounters`에는 롤백된 트랜잭션이 올린 건수가 남아 있을 수 있으므로, 실패한 실행의 요약은 마지막으로 커밋된 `saveProgress`의 값이어야 한다. `SUCCEEDED`일 때만 종료 트랜잭션이 `snapshot()`을 적는다(이때는 모든 쓰기가 커밋된 뒤다). `RunLostException`이면 기록하지 않고 그대로 던진다.
  - `RunGuard.requireOwned(RunContext run)` (`Propagation.MANDATORY`): 실행 행을 `FOR UPDATE`로 읽어 `RUNNING`이 아니면 `RunLostException`, 맞으면 `lease_until = now + lease`로 연장한다.
  - `RunGuard.saveProgress(RunContext run)` (`Propagation.MANDATORY`): `summary`에 `run.counters().snapshot()`을 JSON 문자열로 적는다. 쓰기 트랜잭션이 건수를 올린 뒤 커밋 직전에 부르므로, 커밋된 행과 요약의 건수가 항상 같다. `FAILED`·`ABANDONED`로 끝난 실행에도 마지막으로 커밋된 처리 건수가 남는다.
  - `SettlementJobRunRepository.lastSuccessfulStart(JobType type) -> Optional<Instant>`(가장 최근 `SUCCEEDED`의 `started_at`).

- [ ] **Step 1: 실패 테스트**

```java
@Test void sameTypeAndScopeConflictsEvenOnDifferentBusinessDates() { /* 본문을 래치로 붙잡고 두 번째 요청 → SettlementJobRunningException (Q-8) */ }
@Test void differentScopeOrTypeRunsTogether() { /* IMPORT_TRANSACTIONS A와 B, IMPORT_TRANSACTIONS A와 IMPORT_ACQUISITIONS A */ }
@Test void reconcileExcludesAndIsExcludedByEverything() { /* R-3 */ }
@Test void expiredLeaseIsAbandonedAndNewRunStarts() { /* J-1: lease 전 예외, 시계 +lease 뒤 이전 행 ABANDONED·새 행 RUNNING */ }
@Test void bodyFailureMarksFailedWithCountsSoFarAndRethrows() { /* 본문이 guard를 한 번 지난 뒤 예외 → FAILED, finished_at, summary에 그때까지의 건수 */ }
@Test void abandonedRunKeepsLastCommittedCountsAndGetsFinishedAt() { /* 쓰기 트랜잭션 하나(건수 5, saveProgress)를 커밋한 직후 중단 → ABANDONED의 summary가 5, finished_at 있음 */ }
@Test void rolledBackWriteDoesNotLeaveItsCountsEvenAfterFailedFinish() { /* 5건 커밋(saveProgress) → 3건을 올린 트랜잭션이 롤백되며 본문이 예외 → 실행 FAILED까지 끝난 뒤 저장된 summary가 5 */ }
@Test void successCallbackAndSucceededCommitTogether() { /* 콜백이 쓴 행과 SUCCEEDED가 같이 보인다. 콜백 예외 → 콜백의 쓰기 롤백, 실행 FAILED */ }
@Test void summaryAndOperatorAndReasonAreStored() {}
@Test void abandonedRunFailsGuardAndWritesNothing() { /* ABANDONED 뒤 requireOwned → RunLostException, 종료 기록 없음 */ }
@Test void guardExtendsLease() {}
@Test void concurrentStartsOfSameJobInsertOneRunningRow() { /* 스레드 2개 동시 시작 → RUNNING 1행 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementJobRunnerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "정산 작업 실행 기록: 배타, lease, 실행 소유 확인".

---

### Task 5: 청구 생성 (설계 §5.6 청구 대상·상태·1단계)

**Files:**
- Create (`settlement.domain`): `AcquisitionRequest.java`, `AcquisitionKind.java`, `AcquisitionRequestStatus.java`
- Create (`settlement.infrastructure`): `AcquisitionRequestRepository.java`, `CardLedgerReader.java`
- Create (`settlement.application`): `AcquisitionRequestCreator.java`
- Test: `settlement/domain/AcquisitionRequestTest.java`, `settlement/application/AcquisitionRequestCreatorTest.java`

**Interfaces:**
- Consumes: `RunGuard`, `RunContext`(Task 4), `BusinessCalendar`, `SettlementProperties`(Task 3).
- Produces:
  - `enum AcquisitionKind { PURCHASE, REFUND }`, `enum AcquisitionRequestStatus { CREATED, UNKNOWN, ACCEPTED, REJECTED, NETTED }`.
  - `record CardEntry(long entryId, long legId, long paymentId, String action, Money amount, String provider, String extTxId, String authorizationExtTxId, Instant createdAt, Instant attemptCreatedAt)` — `action`은 `AUTHORIZE`|`CANCEL`. `extTxId`는 그 원장 시도의 외부 거래 ID, `authorizationExtTxId`는 같은 Leg의 승인 원장 시도의 외부 거래 ID(승인 원장은 자기 값).
  - `CardLedgerReader`: `List<CardEntry> findWithoutRequest(String provider, Instant createdBefore)`(`attempt_id IS NOT NULL`, 청구 행 없음, `AUTHORIZE` 먼저, 다음 `id` 순), `boolean cancelEntryExists(long legId)`, `Optional<CardEntry> findEntry(long entryId)`.
  - `AcquisitionRequest`: 정적 생성 `create(CardEntry entry, AcquisitionKind kind, AcquisitionRequestStatus initial /*CREATED|NETTED*/, String merchantId, LocalDate businessDate, Instant now)`. `requestId()` = `"ACQ-" + entryId`. `boolean isUnsent()`(`CREATED && submitCount == 0`), `boolean isSent()`(`ACCEPTED`, `UNKNOWN`, `submitCount > 0`인 `CREATED`), `void net(Instant now)`(`isUnsent()`가 아니면 `IllegalStateException`), `void markSubmitting(Instant now)`(`submitCount++`, `submittedAt`), `boolean applyResult(AcquisitionRequestStatus result, String rejectCode, Instant now)`(현재 `CREATED`·`UNKNOWN`일 때만 바꾸고 true). 상태를 바꾸는 메서드는 모두 `updatedAt`을 갱신한다.
  - `AcquisitionRequestRepository`: `Optional<AcquisitionRequest> findByPaymentEntryId(long)`, `Optional<AcquisitionRequest> findByIdForUpdate(long id)`, `Optional<AcquisitionRequest> findByProviderAndRequestIdForUpdate(String provider, String requestId)`, `List<Long> findSubmittableIds(String provider, LocalDate upTo)`(`CREATED`·`UNKNOWN`, `business_date ≤ upTo`, `id` 순).
  - `AcquisitionRequestCreator.create(String provider, LocalDate businessDate, RunContext run)` — 트랜잭션 하나. 건수는 `run.counters()`의 `created`, `netted`, `deferred`에 더한다. `requireOwned` 뒤 `findWithoutRequest(provider, calendar.endOf(businessDate))`를 읽어 설계 §5.6 1단계 표대로 만든다. `deferred`는 이번에 만들지 않은 `CANCEL` 원장 수.

- [ ] **Step 1: 실패 테스트**

```java
// AcquisitionRequestTest
@Test void netIsAllowedOnlyWhenNeverSubmitted() {}  @Test void applyResultDoesNotOverwriteFinalStates() {}
@Test void unknownResultAfterAcceptedIsIgnored() {}  @Test void everyTransitionTouchesUpdatedAt() {}
// AcquisitionRequestCreatorTest
@Test void authorizationBecomesPurchaseCreated() {}
@Test void authorizationWithCancelEntryIsNettedTogetherWithItsRefund() { /* 같은 실행에서 PURCHASE NETTED, REFUND NETTED */ }
@Test void cancelAfterAcceptedPurchaseBecomesRefundCreated() {}
@Test void cancelIsDeferredWhilePurchaseIsCreatedOrUnknown() { /* 청구 행이 생기지 않고 deferred 1 */ }
@Test void cancelAfterRejectedPurchaseIsNetted() {}
@Test void lateCommittedEntryIsPickedByNextRunWithThatRunsBusinessDate() { /* created_at이 D인 원장을 D 실행 뒤에 삽입 → D+1 실행이 business_date D+1로 만든다 */ }
@Test void pointEntriesAndOtherProvidersAreIgnored() { /* Q-7, Q-9: 포인트 단독·복합결제·보상 취소 건 포함 */ }
@Test void rerunCreatesNothingNew() {}
@Test void lostRunCreatesNothing() { /* 실행 행을 ABANDONED로 만든 뒤 호출 → RunLostException, 청구 0건 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*AcquisitionRequestTest' --tests '*AcquisitionRequestCreatorTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 결제 데이터는 기존 테스트 도우미로 실제 결제·취소를 만들어 준비한다(SQL로 원장을 직접 넣는 것은 "늦게 커밋된 행" 테스트뿐이다).
- [ ] **Step 4: 통과 확인** — PASS. 각 테스트 끝에서 `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "매입 청구 생성".

---

### Task 6: 청구 전송 (설계 §5.6 2단계)

**Files:**
- Create (`gateway.port`): `SettlementGateway.java`, `AcquisitionSubmission.java`, `AcquisitionSubmitResult.java`, `SettlementFileResult.java`
- Create (`gateway.adapter`): `HttpSettlementGateway.java`, `SettlementGatewayProperties.java`
- Modify: `gateway/adapter/GatewayConfig.java`(`SettlementGateway` 빈, 결제사별 `RestClient`를 정산용 timeout으로 따로 만든다)
- Create (`settlement.application`): `AcquisitionSubmitter.java`. Create (`settlement.batch`): `SubmitAcquisitionJob.java`
- Test: `gateway/adapter/HttpSettlementGatewayTest.java`, `settlement/application/AcquisitionSubmitterTest.java`, `settlement/batch/SubmitAcquisitionJobTest.java`

**Interfaces:**
- Consumes: Task 4·5, Mock의 `POST /v1/acquisitions`·`GET /v1/settlement-files/{type}`(Task 1·2).
- Produces:
  - `interface SettlementGateway { AcquisitionSubmitResult submit(AcquisitionSubmission submission); SettlementFileResult download(String provider, String fileType, LocalDate businessDate, long maxBytes); }` — `fileType`은 `transactions`|`acquisitions`. `maxBytes`는 호출자가 `settlement.import.max-file-bytes`를 넘긴다(상한 설정은 하나만 둔다).
  - `record AcquisitionSubmission(String provider, String requestId, String kind, String originalExtTxId, String cancelExtTxId, long amount, String merchantId, LocalDate businessDate)`.
  - `sealed interface AcquisitionSubmitResult { record Accepted(LocalDate acquisitionDate) …; record Rejected(String rejectCode) …; record Unknown(String reason) …; }`. 200이고 `application/json`이며 본문의 `requestId`가 요청과 같고 `status`가 `ACCEPTED`(그리고 `rejectCode` 없음, `acquisitionDate`가 날짜 형식) 또는 `REJECTED`(그리고 `rejectCode`가 1~64자, `acquisitionDate` 없음)일 때만 확정. 앱은 `acquisitionDate`를 저장하지 않는다(매입 영업일의 근거는 매입 결과 파일이다). 409이고 JSON 본문의 `code`가 `REQUEST_ID_CONFLICT`면 `Rejected("REQUEST_ID_CONFLICT")`. 그 밖(timeout, 연결 실패, 4xx·5xx와 그 밖의 409, 본문 계약 위반, 16KB 초과)은 모두 `Unknown`.
  - `sealed interface SettlementFileResult { record Downloaded(byte[] content) …; record TooLarge() …; record Unavailable(String reason) …; }`. 200이고 `text/csv`일 때만 `Downloaded`. 본문은 `maxBytes + 1`바이트까지만 읽고 넘으면 `TooLarge`(원천 장애가 아니라 파일 거부다).
  - `record SettlementGatewayProperties(Duration connectTimeout, Duration readTimeout)` (`@ConfigurationProperties("settlement.gateway")`. 기본값은 `GatewayProperties.Provider`의 기본 timeout, 0 이하면 기동 실패). `gateway`는 `settlement`를 import하지 않는다.
  - `AcquisitionSubmitter.submitOne(long requestRowId, RunContext run) -> AcquisitionRequestStatus` (`Propagation.NEVER`).
    - TX-A: `requireOwned` → 행 잠금 → `CREATED`·`UNKNOWN`이 아니면 그대로 반환. `PURCHASE`이고 `isUnsent()`이고 `cancelEntryExists(legId)`면 `net`하고 반환. 아니면 `markSubmitting`.
    - `hooks.afterSubmitCommitted` → 트랜잭션 밖 `gateway.submit` → `hooks.afterSubmitResponse`.
    - TX-B: `requireOwned` → 행 잠금 → `applyResult`(Accepted→`ACCEPTED`, Rejected→`REJECTED`+코드, Unknown→`UNKNOWN`).
    - 요청 본문: `PURCHASE`는 `originalExtTxId = entry.extTxId`, `cancelExtTxId = null`. `REFUND`는 `originalExtTxId = entry.authorizationExtTxId`, `cancelExtTxId = entry.extTxId`. `businessDate`는 청구의 `business_date`.
  - `SubmitAcquisitionJob.run(LocalDate businessDate, String provider, String triggeredBy, String reason) -> JobRunSummary`: `SettlementJobRunner`로 감싸 `creator.create` → `findSubmittableIds(provider, businessDate)`를 하나씩 `submitOne`. 요약 키 `created`, `netted`, `deferred`, `accepted`, `rejected`, `unknown`. `UNKNOWN`이 남아도 `SUCCEEDED`.

- [ ] **Step 1: 실패 테스트**

```java
// HttpSettlementGatewayTest (MockRestServiceServer)
@Test void acceptedAndRejectedBodiesAreConfirmed() {}
@Test void contractViolatingBodyIsUnknown() { /* 다른 requestId / 알 수 없는 status / ACCEPTED+rejectCode / ACCEPTED인데 acquisitionDate 없음·형식 오류 / REJECTED인데 rejectCode 없음 (Review Focus 3) */ }
@Test void non200AndTimeoutAndOversizedBodyAreUnknown() { /* 요청 ID 충돌이 아닌 409, 500, 응답 timeout. 충돌 409는 Rejected */ }
@Test void downloadReturnsBytesOnlyFor200Csv() { /* 409·500·다른 Content-Type은 Unavailable, 상한 초과는 TooLarge */ }
// AcquisitionSubmitterTest
@Test void responseLossBecomesUnknownThenAcceptedOnResend() { /* Q-2: DELAY_RESPONSE, Mock 접수 1건, submit_count 2 */ }
@Test void crashBeforeSendLeavesCreatedAndResendIsAccepted() { /* Q-3: afterSubmitCommitted에서 예외 */ }
@Test void neverSubmittedPurchaseIsNettedWhenCanceledAndSoIsItsRefund() { /* Q-4: PURCHASE NETTED, 다음 실행에서 REFUND NETTED, Mock 접수 0건 */ }
@Test void unknownPurchaseIsResentNotNettedAfterCancel() { /* Q-5 */ }
@Test void sentButUnrecordedPurchaseIsNotNettedAfterCancel() { /* Q-5': afterSubmitResponse에서 예외 → CREATED·submit_count 1 → 취소 → 재실행 ACCEPTED → 그 다음 실행에서 REFUND ACCEPTED. Mock의 접수 기록은 PURCHASE 1건·REFUND 1건 */ }
@Test void cancelWinningAtMockRejectsPurchaseAndNetsRefund() { /* Q-6: PURCHASE REJECTED(ALREADY_CANCELED), 다음 실행에서 REFUND NETTED */ }
@Test void requestsGoOnlyToTheProviderOfTheOriginalAuthorization() { /* Q-9: A·B 각각 결제 → A 실행 뒤 Mock A 접수 1·Mock B 접수 0, B의 청구 행 없음 */ }
@Test void lateUnknownResultDoesNotOverwriteAccepted() { /* J-2: 이전 실행이 ABANDONED된 뒤 TX-B → RunLostException, 청구 ACCEPTED 그대로 */ }
@Test void submissionDoesNotTouchProviderCircuits() { /* 실패를 쌓아도 providerCircuits 상태 CLOSED */ }
// SubmitAcquisitionJobTest
@Test void jobCreatesThenSubmitsAndSummarizes() {}
@Test void olderUnknownRequestsAreResent() { /* Q-10의 재전송 부분: business_date가 이전인 UNKNOWN도 보낸다 */ }
@Test void refundIsCreatedInTheRunAfterPurchaseIsConfirmed() { /* PURCHASE UNKNOWN → 다음 실행 ACCEPTED → 그 다음 실행에서 REFUND CREATED→ACCEPTED */ }
@Test void sameProviderJobsAreExclusiveAcrossDates() { /* Q-8 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*HttpSettlementGatewayTest' --tests '*AcquisitionSubmitterTest' --tests '*SubmitAcquisitionJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 어댑터의 본문 검증·크기 상한·로그 규칙은 `HttpPaymentGateway`를 따른다.
- [ ] **Step 4: 통과 확인** — PASS, 각 통합 테스트 끝에서 `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "매입 청구 전송: 응답 유실은 UNKNOWN, 같은 요청 ID 재전송으로 확정".

---

### Task 7: 원천 파일 파서 (설계 §5.5 형식·검증)

**Files:**
- Create (`settlement.domain`): `SourceType.java`. Create (`settlement.application`): `SourceFileParser.java`, `ParsedSourceFile.java`, `SourceFileRejectedException.java`
- Test: `settlement/application/SourceFileParserTest.java`

**Interfaces:**
- Produces:
  - `enum SourceType { TRANSACTIONS, ACQUISITIONS }` — `fileType()`은 `transactions`|`acquisitions`.
  - `SourceFileParser.parse(SourceType type, String source, LocalDate businessDate, byte[] content) -> ParsedSourceFile` (상태 없음, `BusinessCalendar`만 받는다).
  - `record ParsedSourceFile(SourceType type, String source, LocalDate businessDate, List<TransactionRow> transactions, List<AcquisitionRow> acquisitions)`. `record TransactionRow(int lineNo, String kind, String extTxId, String merchantRequestId, String originalExtTxId, long amount, Instant occurredAt)`, `record AcquisitionRow(int lineNo, String externalAcquisitionId, String requestId, String kind, long amount, String status, String rejectCode, Instant acquiredAt, LocalDate acquisitionDate)`. `lineNo`는 파일의 1부터 센 줄 번호(인용된 줄바꿈이 있으면 그 행이 시작하는 줄).
  - `SourceFileRejectedException(RejectReason reason)`, `enum RejectReason { TOO_LARGE, INVALID_ENCODING, HEADER_MISMATCH, COLUMN_MISMATCH, MALFORMED_ROW, ROW_OUT_OF_BUSINESS_DATE, TRAILER_MISSING, ROW_COUNT_MISMATCH, AMOUNT_SUM_MISMATCH }`. `TOO_LARGE`는 파서가 아니라 크기를 재는 쪽(내려받기, 업로드)이 던진다. 이때는 원본을 저장하지 않으므로 `import_file` 행이 없다.
  - 행 규칙: `kind`는 거래 내역 `AUTH`|`CANCEL`, 매입 결과 `PURCHASE`|`REFUND`. `status`는 `ACQUIRED`|`REJECTED`. ID 필드는 1\~64자. `originalExtTxId`는 `CANCEL`에 필수·`AUTH`에 빈 값. `rejectCode`는 `REJECTED`에 필수(1\~64자)·`ACQUIRED`에 빈 값. 금액은 `[1-9][0-9]*`이고 `long` 범위. `occurredAt`은 영업일 구간 안, `acquisitionDate`는 머리행 영업일과 같아야 한다. 컬럼 수가 다르거나 꼬리행 뒤에 내용이 있으면 `MALFORMED_ROW`.

- [ ] **Step 1: 실패 테스트**

```java
@Test void parsesTransactionsAndAcquisitions() {}
@Test void parsesQuotedFieldsWithCommaQuoteAndNewline() { /* I-7의 파서 쪽: lineNo 포함 */ }
@Test void emptyFileWithHeaderAndTrailerIsValid() {}
@Test void rejectsHeaderMismatch() { /* 종류·출처·영업일 각각, 항목 수가 4가 아님 */ }
@Test void rejectsTruncatedOrTrailerMismatch() { /* 꼬리행 없음 / 행 수 다름 / 합계 다름 (I-4) */ }
@Test void rejectsRowOutsideBusinessDate() { /* acquisitionDate ≠ 머리행, occurredAt이 구간 밖 (I-4) */ }
@Test void rejectsNonPositiveOrNonIntegerAmounts() { /* 0, -1, 1.0, 1e3, +1, 01 (Review Focus 1) */ }
@Test void rejectsAmountSumOverflow() { /* Long.MAX_VALUE 두 행 (Review Focus 1) */ }
@Test void rejectsBomAndCrlf() { /* Review Focus 2 */ }
@Test void acceptsMissingFinalNewline() { /* Review Focus 2 */ }
@Test void rejectsInvalidUtf8AndOverlongIds() {}
@Test void rejectsFieldCombinations() { /* AUTH에 originalExtTxId, ACQUIRED에 rejectCode 등 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SourceFileParserTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 직접 작성한 RFC 4180 파서(의존성 추가 없음).
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "원천 파일 파서와 검증".

---

### Task 8: 이슈 모델 (설계 §5.7 이슈의 수명)

**Files:**
- Create (`settlement.domain`): `ReconciliationIssue.java`, `IssueStage.java`, `IssueType.java`, `IssueStatus.java`, `IssueHandling.java`, `SourceRef.java`, `Verdict.java`
- Create (`settlement.infrastructure`): `ReconciliationIssueRepository.java`. Create (`settlement.application`): `IssueRecorder.java`
- Test: `settlement/domain/SourceRefTest.java`, `settlement/domain/IssueTypeTest.java`, `settlement/application/IssueRecorderTest.java`

**Interfaces:**
- Produces:
  - `enum IssueStage { AUTHORIZATION, ACQUISITION, INTERNAL }`, `enum IssueStatus { WAITING, OPEN, RESOLVED }`, `enum IssueHandling { AUTO, MANUAL }`.
  - `enum IssueType`과 `handling()`: AUTO = `INTERNAL_MISSING`, `EXTERNAL_MISSING`, `NOT_ACQUIRED`, `SOURCE_FILE_MISSING`. MANUAL = `DUPLICATE_EXTERNAL`, `AMOUNT_MISMATCH`, `EXTERNAL_ID_MISMATCH`, `ACQUISITION_REJECTED`, `UNEXPECTED_ACQUISITION`, `ACQUISITION_KIND_MISMATCH`, `ACQUISITION_AMOUNT_MISMATCH`, `ACQUISITION_LATE`, `DUPLICATE_ACQUISITION`, `ORPHAN_POINT_RESERVATION`, `SOURCE_CONFLICT`.
  - `SourceRef.of(String prefix, Object... parts) -> String`: `prefix`와 각 요소를 `:`로 잇고 요소의 `%`→`%25`, `:`→`%3A`. 결과가 400자를 넘으면 `IllegalArgumentException`. 가장 긴 조합(거래 내역 상충: 접두 17자 + 결제사 16자 + `CANCEL` + 전부 인코딩된 64자 ID 192자 + 파일 ID 19자 + 줄 번호 10자 + 구분자)이 270자 안팎이라 넘지 않는다. 유일 키 길이는 (16 + 400 + 40) × 4바이트로 InnoDB 한도 3072바이트 안이다.
  - `sealed interface Verdict { record Raise(IssueStatus status, Money expectedAmount, Money actualAmount, String detail, String provider, Long paymentId) implements Verdict; record Clear(String resolutionRef) implements Verdict; }` — `Raise.status`는 `WAITING`|`OPEN`, 금액은 없으면 null. `Clear.resolutionRef`는 해소 근거가 된 레코드의 참조이고 근거가 레코드가 아니면 null이다.
  - `IssueRecorder.apply(IssueStage stage, String sourceRef, Map<IssueType, Verdict> verdicts, LocalDate evaluatedDate, RunContext run)` (`@Transactional`, 맨 앞에서 `hooks.beforeIssueWrite(runId)` 다음 `requireOwned`). `Raise`: 없으면 삽입(`first_seen_at = last_seen_at = now`, `business_date = evaluatedDate`), 있으면 `status`·금액·`difference`·`detail`·`last_seen_at` 갱신(`RESOLVED`였으면 `resolved_at`·`resolution_ref`를 비운다, `first_seen_at`·`business_date`는 유지). `Clear`: `WAITING`·`OPEN`인 행만 `RESOLVED`(`resolved_at = now`, `resolution_ref = Clear.resolutionRef`). 맵에 없는 유형은 건드리지 않는다. `difference = actual − expected`(둘 다 있을 때).
  - `IssueRecorder.recordConflict(IssueStage stage, String sourceRef, Money expectedAmount, Money actualAmount, String detail, String provider, LocalDate date, RunContext run)`: `SOURCE_CONFLICT`를 없을 때만 삽입(`OPEN`). 있으면 아무것도 바꾸지 않는다.
  - `ReconciliationIssueRepository`: `List<ReconciliationIssue> findOpenExcluding(IssueType excluded)`(`WAITING`·`OPEN`), 필터·페이지 조회(Task 13이 쓴다).

- [ ] **Step 1: 실패 테스트**

```java
// SourceRefTest
@Test void joinsPartsAndEscapesPercentAndColon() { /* ("AUTH","A","a:b%c") → "AUTH:A:a%3Ab%25c"; ("X","a:b","c") ≠ ("X","a","b:c") */ }
@Test void longestAllowedConflictRefFits() { /* 16자 결제사, CANCEL, ':' 64개인 ID, Long.MAX_VALUE 파일 ID, Integer.MAX_VALUE 줄 번호 → 예외 없음 */ }
// IssueTypeTest
@Test void everyTypeHasExactlyOneHandling() {}
// IssueRecorderTest
@Test void raiseInsertsThenUpdatesKeepingFirstSeen() { /* R-1: 두 번 적용 → 행 1, first_seen_at 유지, last_seen_at·detail 갱신 */ }
@Test void waitingBecomesOpenOnSameRow() {}
@Test void clearResolvesOnlyOpenOrWaitingAndStoresResolutionRef() {}
@Test void raiseAfterResolvedReopensSameRowAndClearsResolution() { /* R-2: resolved_at·resolution_ref가 비워진다 */ }
@Test void absentTypeIsLeftUntouched() { /* AMOUNT_MISMATCH OPEN 상태에서 맵에 DUPLICATE_EXTERNAL만 → AMOUNT_MISMATCH 그대로 */ }
@Test void conflictIsInsertedOnce() {}
@Test void lostRunWritesNothing() { /* J-3의 기록 쪽: beforeIssueWrite에서 실행을 ABANDONED로 → RunLostException, 이슈 0건 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SourceRefTest' --tests '*IssueTypeTest' --tests '*IssueRecorderTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "대사 이슈 모델과 판정 반영".

---

### Task 9: 원천 파일 적재 (설계 §5.5 적재, §5.4 `preceded_submission`, §5.1 D와 D−1)

**Files:**
- Create (`settlement.domain`): `ImportFile.java`, `ImportFileStatus.java`, `ProviderTransactionRecord.java`, `AcquisitionRecord.java`
- Create (`settlement.infrastructure`): `ImportFileRepository.java`, `ProviderTransactionRecordRepository.java`, `AcquisitionRecordRepository.java`
- Create (`settlement.application`): `SourceFileImporter.java`, `ImportSummary.java`, `SettlementSourceUnavailableException.java`. Create (`settlement.batch`): `ImportSourceFileJob.java`
- Test: `settlement/application/SourceFileImporterTest.java`, `settlement/batch/ImportSourceFileJobTest.java`

**Interfaces:**
- Consumes: `SourceFileParser`(Task 7), `IssueRecorder.recordConflict`(Task 8), `SettlementGateway.download`(Task 6), `AcquisitionRequestRepository.findByProviderAndRequestIdForUpdate`(Task 5), `RunGuard`.
- Produces:
  - `enum ImportFileStatus { LOADING, LOADED, REJECTED }`.
  - `record ImportSummary(long importFileId, ImportFileStatus status, int inserted, int duplicates, int conflicts, boolean alreadyKnown)`.
  - `SourceFileImporter.importFile(SourceType type, String source, LocalDate businessDate, byte[] content, RunContext run) -> ImportSummary` (`Propagation.NEVER`):
    0. 같은 (`type`, `source`)의 `LOADING` 파일을 `id` 순으로 저장된 `content`로 먼저 끝낸다. 실패하면 예외를 그대로 던지고 새 파일은 손대지 않는다.
    1. SHA-256으로 기존 파일 조회. `LOADED`면 `import_file`에 저장된 세 건수로 `ImportSummary`를 만들어 `alreadyKnown = true`로 반환한다(처음 적재했을 때와 같은 값). `REJECTED`는 저장된 사유로 `SourceFileRejectedException`을 다시 던진다.
    2. 파싱. 거부면 `REJECTED` 행(원본·사유 포함)을 커밋한 뒤 `SourceFileRejectedException`.
    3. `LOADING` 행 커밋 → `chunkSize`행씩 트랜잭션(`requireOwned` 먼저, 그 청크의 건수를 `import_file`의 세 건수 컬럼과 `run.counters()`에 더하고 `saveProgress`) → 청크마다 `hooks.afterChunkCommitted` → 마지막에 `LOADED`·`completed_at`.
    - `import_file`의 세 건수는 PDF·설계에 없는 컬럼이다. "이미 적재한 파일은 이전 결과를 돌려준다"(설계 §5.5)를 지키려고 둔다. Task 14가 결정 기록에 적는다.
    - 중단된 파일을 처음부터 다시 훑을 때는 세 건수를 0으로 되돌린 뒤 다시 센다. 이때 기존 레코드의 `import_file_id`와 `line_no`가 지금 파일·지금 줄과 같으면 이 파일이 넣은 행이므로 `inserted`로 센다. 그래서 재개해도 한 번에 끝낸 경우와 건수가 같다. 재개로 다시 센 건수는 `run.counters()`에 한 번만 반영한다.
  - 행 처리: 유일 키로 조회. 없으면 삽입, 업무 필드가 모두 같으면 건너뜀, 다르면 건너뛰고 `recordConflict`. 상충 이슈의 `source_ref`: 거래 내역 `SourceRef.of("SRC", "TRANSACTIONS", provider, kind, extTxId, importFileId, lineNo)`, 매입 결과 `SourceRef.of("SRC", "ACQUISITIONS", provider, externalAcquisitionId, importFileId, lineNo)`. `stage`는 각각 `AUTHORIZATION`, `ACQUISITION`. `expected_amount` = 기존 금액, `actual_amount` = 새 금액, `detail` = 금액 외에 달랐던 필드 이름 목록.
  - 매입 결과를 삽입할 때 같은 트랜잭션에서 `findByProviderAndRequestIdForUpdate(provider, requestId)`로 청구를 잠그고 `preceded_submission = (청구 없음 || submitCount == 0)`. 상태는 보지 않는다. 한 번도 보내지 않은 `NETTED` 청구의 결과도 참이다(설계 §5.4).
  - `ImportSourceFileJob.run(JobType type /*IMPORT_TRANSACTIONS|IMPORT_ACQUISITIONS*/, LocalDate businessDate, String provider, String triggeredBy, String reason) -> JobRunSummary`: `businessDate − 1일` 파일, 이어서 `businessDate` 파일을 내려받아 각각 `importFile`. 하나라도 `Unavailable`이면 받은 것은 적재한 채 `SettlementSourceUnavailableException`, `TooLarge`면 `SourceFileRejectedException(TOO_LARGE)`(둘 다 실행은 `FAILED`, 그 파일의 `import_file`은 없다). 요약 키 `files`, `inserted`, `duplicates`, `conflicts`.
  - `ImportSourceFileJob.upload(SourceType type, String source, LocalDate businessDate, byte[] content, String triggeredBy, String reason) -> JobRunSummary`: `content`가 `settlement.import.max-file-bytes`를 넘으면 실행 기록을 만들기 전에 `SourceFileRejectedException(TOO_LARGE)`. 아니면 같은 작업 종류·`scope`로 실행해 `importFile` 한 번.
  - `ImportFileRepository`: `Optional<Long> findFirstLoadedId(SourceType type, String source, LocalDate businessDate)`(가장 먼저 `LOADED`가 된 파일), `List<ImportFile> findLoadedUnreconciled()`, `void markReconciled(Collection<Long> ids, Instant now)`. 두 레코드 저장소의 조회는 모두 `import_file.status = 'LOADED'`인 레코드만 돌려주는 메서드로 둔다(이름에 `Loaded`를 넣는다). 적재 자신만 상태와 무관한 유일 키 조회를 쓴다.

- [ ] **Step 1: 실패 테스트**

```java
// SourceFileImporterTest
@Test void sameFileTwiceIsNoOpAndReturnsSameCounts() { /* I-1: 중복·상충 행이 섞인 파일로. 두 번째 반환의 inserted·duplicates·conflicts가 첫 번째와 같다 */ }
@Test void resumedLoadReportsSameCountsAsUninterruptedLoad() { /* 중단 뒤 재개한 파일의 세 건수 = 같은 파일을 한 번에 적재한 경우 */ }
@Test void interruptedLoadIsInvisibleThenCompletedOnReimport() { /* I-2: afterChunkCommitted(…, 1)에서 예외 → LOADING, Loaded 조회 0건 → 재적재 LOADED, 누락·중복 0 */ }
@Test void laterFileFinishesEarlierLoadingFileFirst() { /* I-2': 같은 영업일의 해시 다른 파일 B */ }
@Test void loadingFileOfAnotherBusinessDateIsFinishedFirst() { /* I-2'' */ }
@Test void conflictingRowKeepsExistingAndRaisesOneIssuePerRow() { /* I-3: B(110,000)·C(120,000) → 이슈 2건, 각 금액과 source_ref의 파일·줄이 같은 행. B 재적재로 늘지 않음 */ }
@Test void conflictsOfDifferentSourceTypesAndColonIdsDoNotCollide() { /* I-3': ':'와 '%'만으로 된 64자 ID의 상충도 저장된다 */ }
@Test void rejectedFileLeavesRejectedRowAndNoRecords() { /* I-4 */ }
@Test void changedFileOfSameDayInsertsOnlyNewRows() { /* I-5 */ }
@Test void caseDifferentIdsAreDifferentRecords() { /* I-6 */ }
@Test void specialCharacterRequestIdRoundTripsFromMock() { /* I-7: Mock 승인 → 내려받기 → 적재 → merchant_request_id 원래 값 */ }
@Test void acquisitionResultBeforeFirstSubmitIsFlagged() { /* 청구 없음 → true, CREATED·submit_count 0 → true, NETTED·submit_count 0 → true, submit_count 1 → false. 시계는 옮기지 않는다 */ }
@Test void lostRunStopsLoading() {}
// ImportSourceFileJobTest
@Test void jobDownloadsPreviousDayAndRequestedDay() { /* I-5': import_file 2건, 다음 날 실행에서 같은 D−1 파일은 늘지 않음 */ }
@Test void downloadFailureFailsJobButKeepsLoadedFileAndCounts() { /* I-5': Mock 시계만 뒤로 두어 D 파일이 409 → SettlementSourceUnavailableException, D−1은 LOADED, 실행 FAILED의 summary에 D−1의 건수 */ }
@Test void oversizedDownloadIsRejectedWithoutImportFile() { /* max-file-bytes를 작게 둔 컨텍스트 → SourceFileRejectedException(TOO_LARGE), 그 파일의 import_file 0건 */ }
@Test void sameSourceImportsAreExclusiveAcrossDates() { /* I-2''' */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SourceFileImporterTest' --tests '*ImportSourceFileJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS, `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "원천 파일 적재: 원본 보존, 중복·상충 구분, 중단 파일 선완료".

---

### Task 10: 대사 골격, 원천 도착, 내부 점검 (설계 §5.7 평가 대상·원천 도착·내부 점검, §5.8)

**Files:**
- Create (`settlement.application`): `StageReconciler.java`, `ReconcileScope.java`, `ReconcileTargets.java`, `SourceArrivalReconciler.java`, `InternalCheckReconciler.java`
- Create (`settlement.infrastructure`): `ReconcileTargetReader.java`, `PointReservationReader.java`. Create (`settlement.batch`): `ReconcileJob.java`
- Test: `settlement/batch/ReconcileJobTest.java`, `settlement/application/ReconcileTargetsTest.java`

**Interfaces:**
- Consumes: Task 4·8·9, `GatewayProperties.providers()`의 키 집합(설정된 결제사. `gateway.adapter`가 아니라 문자열 집합을 `SettlementConfig`가 `@Value`·`Environment`로 읽어 `Set<String> settlementProviders` 빈으로 준다. `settlement`는 `gateway.adapter`를 import하지 않는다).
- Produces:
  - `record ReconcileScope(LocalDate businessDate, LocalDate today, Instant now, RunContext run)`.
  - `record AuthKey(String provider, String kind /*AUTH|CANCEL*/, String requestId)`.
  - `record ReconcileTargets(Set<AuthKey> authKeys, Set<Long> entryIds, Set<Long> orphanAcquisitionRecordIds, List<Long> importFileIds)`.
  - `ReconcileTargetReader.collect(LocalDate businessDate, Instant lastSuccessfulStart /*nullable*/) -> ReconcileTargets`. 설계 §5.7 평가 대상 1~3:
    - 원장: `created_at`이 D 구간인 카드 원장, `business_date = D`인 청구의 원장, 청구가 없는 카드 원장(`created_at < endOf(D)`), `updated_at ≥ lastSuccessfulStart`인 청구의 원장(null이면 모든 청구). 각 원장은 `entryIds`에 넣고 그 원장의 승인 키(`provider`, `AUTHORIZE→AUTH`·`CANCEL→CANCEL`, 시도의 `merchant_request_id`)를 `authKeys`에 넣는다.
    - 새 원천: `findLoadedUnreconciled()`의 파일(→ `importFileIds`). 거래 내역 행은 `authKeys`, 매입 결과 행은 대응 청구가 있으면 그 원장을 `entryIds`·`authKeys`에, 없으면 `orphanAcquisitionRecordIds`에.
    - 열린 이슈: `findOpenExcluding(SOURCE_CONFLICT)`의 `source_ref`를 풀어 `AUTH:`/`CANCEL:` → `authKeys`, `ENTRY:` → `entryIds`(+그 승인 키), `ACQREC:` → 그 레코드는 대응 청구가 있든 없든 `orphanAcquisitionRecordIds`에 넣고(Task 12가 해소 여부를 판정한다), 대응 청구가 있으면 그 원장도 `entryIds`·`authKeys`에 넣는다. `FILE:`·`RESERVATION:`은 각 재조정기가 스스로 다시 본다.
  - `interface StageReconciler { void reconcile(ReconcileTargets targets, ReconcileScope scope); }` — 빈 순서 `@Order`: 승인 1, 매입 2, 원천 도착 3, 내부 점검 4.
  - `SourceArrivalReconciler`(3): 설정된 결제사 × {`TRANSACTIONS`, `ACQUISITIONS`} × {영업일 D, 그리고 열린 `SOURCE_FILE_MISSING` 이슈의 영업일}. `findFirstLoadedId`가 있으면 `Clear(SourceRef.of("IMPORT_FILE", id))`, 없으면 `Raise`(오늘 ≤ 그 영업일 + `pendingDueDays`면 `WAITING`, 아니면 `OPEN`). `source_ref = SourceRef.of("FILE", type, provider, date)`, `stage`는 거래 내역 `AUTHORIZATION`, 매입 결과 `ACQUISITION`.
  - `InternalCheckReconciler`(4): `PointReservationReader.findOrphans()`(README "포인트 이상 예약 대조"의 SQL과 같은 조건: `r.status = 'HELD' AND l.status = 'FAILED'`)마다 `Raise(OPEN)`(`source_ref = SourceRef.of("RESERVATION", reservationId)`, `payment_id` 채움). 열린 `ORPHAN_POINT_RESERVATION` 중 이번에 나오지 않은 것은 `Clear`.
  - `ReconcileJob.run(LocalDate businessDate, String triggeredBy, String reason) -> JobRunSummary`: `SettlementJobRunner`(`RECONCILE`, `scope "*"`)의 본문에서 `lastSuccessfulStart(RECONCILE)` 조회 → `collect` → 재조정기를 순서대로. `markReconciled(targets.importFileIds(), now)`는 본문이 아니라 `onSuccessInFinishTx`로 넘겨, 실행을 `SUCCEEDED`로 바꾸는 종료 트랜잭션 안에서 실행한다(Task 4). 요약 키 `authKeys`, `entries`, `orphans`, `files`.

- [ ] **Step 1: 실패 테스트**

```java
// ReconcileTargetsTest
@Test void collectsEntriesOfDayAndEntriesWithoutRequestAndChangedRequests() { /* 설계 평가 대상 1의 세 줄 각각, 원장마다 승인 키 포함 */ }
@Test void collectsUnitsReferencedByUnreconciledFiles() {}
@Test void collectsUnitsOfOpenIssuesButNotSourceConflicts() {}
// ReconcileJobTest
@Test void missingFilesAreWaitingThenOpenThenResolved() { /* F-1: 파일 없이 RECONCILE(D) → WAITING, 기한 뒤 OPEN, 적재 뒤 RESOLVED */ }
@Test void emptyFilesCountAsArrivedAndOnlyMissingProviderIsReported() { /* F-2 */ }
@Test void orphanPointReservationIsReported() { /* X-1: Phase 3 P-6a 상태. 포인트 행은 주입 직후 스냅숏과 같다 */ }
@Test void orphanIssueResolvesWhenReservationIsNoLongerHeld() {}
@Test void rerunKeepsRowsAndFirstSeen() { /* R-1 */ }
@Test void filesAreMarkedReconciledOnlyOnSuccess() { /* R-4: 재조정기 하나가 예외 → reconciled_at NULL, 재실행 뒤 채워지고 결과는 한 번에 성공한 경우와 같다 */ }
@Test void reconciledMarkAndSuccessAreAtomic() { /* 종료 트랜잭션에서 실행 행 갱신이 실패하도록 함 → reconciled_at NULL이고 실행은 SUCCEEDED가 아니다. 재실행이 같은 파일을 다시 본다 */ }
@Test void sourceConflictStaysOpenAfterReconcile() { /* I-3의 대사 쪽 */ }
@Test void lateReturningReconcileWritesNothing() { /* J-3: beforeIssueWrite에서 붙잡고 lease 경과 → 새 대사 완료 → 이전 실행 RunLostException, 이슈·reconciled_at은 새 대사 결과 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*ReconcileTargetsTest' --tests '*ReconcileJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS, `LedgerSnapshot.assertUnchangedSince`(X-1은 주입 뒤 스냅숏 기준).
- [ ] **Step 5: 커밋** — "대사 골격: 평가 대상 수집, 파일 미도착, 이상 예약 점검".

---

### Task 11: 승인 대사 (설계 §5.7 승인 대사)

**Files:**
- Create (`settlement.application`): `AuthorizationFacts.java`, `AuthorizationRules.java`, `AuthorizationReconciler.java`. Create (`settlement.infrastructure`): `AuthorizationFactsReader.java`
- Test: `settlement/application/AuthorizationRulesTest.java`, `settlement/application/AuthorizationReconcileTest.java`

**Interfaces:**
- Consumes: Task 8·10, `ProviderTransactionRecordRepository`(Loaded 조회), `ImportFileRepository.findFirstLoadedId`.
- Produces:
  - `record AuthorizationFacts(AuthKey key, List<ExternalTx> external, InternalAttempt attempt /*nullable*/, List<LocalDate> missingFileDates, LocalDate today, int pendingDueDays)`.
    - `record ExternalTx(long recordId, String extTxId, Money amount, String originalExtTxId, LocalDate businessDate)`.
    - `record InternalAttempt(long paymentId, String status, Money amount, String extTxId, String authorizationExtTxId, Long entryId, LocalDate attemptDate, LocalDate entryDate)` — `entryId`·`entryDate`는 원장이 있을 때만.
    - `missingFileDates`: `attemptDate`부터 `entryDate`까지의 영업일 중 그 결제사의 거래 내역 파일이 `LOADED`가 아닌 날(원장이 없으면 빈 목록).
  - `AuthorizationFactsReader.read(AuthKey key, ReconcileScope scope) -> AuthorizationFacts`: 내부 시도는 `payment_attempt`에서 `provider`, `operation`(`AUTH→AUTHORIZE`, `CANCEL→CANCEL`), `merchant_request_id`로 찾는다.
  - `AuthorizationRules.judge(AuthorizationFacts f) -> Map<IssueType, Verdict>` (순수 함수):
    - `DUPLICATE_EXTERNAL`: 서로 다른 `extTxId`가 2개 이상이면 `Raise(OPEN)`, 아니면 `Clear`.
    - `EXTERNAL_MISSING`: 외부 0건이고 원장이 있으면 `Raise`(`missingFileDates`가 비지 않았고 `today ≤ entryDate + pendingDueDays`면 `WAITING`, 아니면 `OPEN`). 그 밖은 `Clear`(외부가 있으면 근거 `SourceRef.of("TXREC", 가장 먼저 적재된 외부 recordId)`, 없으면 null).
    - `INTERNAL_MISSING`: 외부 1건 이상이고 원장이 없으면 `Raise`. 시도가 `SENDING`·`UNKNOWN`이고 `today ≤ (외부 중 가장 이른 businessDate) + pendingDueDays`면 `WAITING`, 그 밖(기한 경과, `REJECTED`·`NOT_SENT`, 시도 없음)은 `OPEN`. `detail`에 시도 상태(없으면 `NO_ATTEMPT`). 그 밖은 `Clear`(원장이 있으면 근거 `SourceRef.of("ENTRY", entryId)`).
    - `AMOUNT_MISMATCH`, `EXTERNAL_ID_MISMATCH`: 외부가 정확히 1건이고 원장이 있을 때만 맵에 넣는다. 금액이 다르면 `Raise(OPEN, expected = 내부, actual = 외부)`, 같으면 `Clear`. 외부 거래 ID가 내부와 다르거나 취소의 `originalExtTxId`가 `authorizationExtTxId`와 다르면 `Raise(OPEN)`, 아니면 `Clear`.
  - `AuthorizationReconciler`(`@Order(1)`): `targets.authKeys()`마다 `read` → `judge` → `IssueRecorder.apply(AUTHORIZATION, SourceRef.of(key.kind(), key.provider(), key.requestId()), …)`.

- [ ] **Step 1: 실패 테스트**

```java
// AuthorizationRulesTest (표 한 행이 테스트 하나)
@Test void matchedPairClearsEverything() {}
@Test void amountDifferenceRaisesAmountMismatchWithDifference() {}
@Test void externalIdOrOriginalIdDifferenceRaisesIdMismatch() {}
@Test void pendingAttemptIsWaitingUntilDueThenOpen() { /* A-2, A-2' */ }
@Test void finalFailedAttemptOrNoAttemptIsOpen() { /* A-1, A-3 */ }
@Test void missingExternalIsWaitingWhileAnyFileInRangeIsMissingAndNotDue() { /* A-5, A-6' */ }
@Test void missingExternalIsOpenWhenAllFilesLoadedOrDue() { /* A-5', A-5'' */ }
@Test void duplicateSkipsAmountAndIdButEvaluatesPresence() { /* 맵에 AMOUNT_MISMATCH·EXTERNAL_ID_MISMATCH 없음, EXTERNAL_MISSING은 Clear (A-4'', A-4''') */ }
@Test void duplicateAcrossDaysUsesEarliestDateForDue() { /* A-4'''' */ }
// AuthorizationReconcileTest (통합)
@Test void lostProviderRecordThenFailedInternallyIsInternalMissing() { /* A-1: 결제·시도·원장 행 불변 */ }
@Test void unknownAttemptWaitsThenResolvesAfterRecovery() { /* A-2 */ }
@Test void recoveryToNotSentUpdatesDetail() { /* A-2'' */ }
@Test void tamperedTransactionsRaiseMismatches() { /* A-4 네 가지 변조 */ }
@Test void sameStringAsAuthAndCancelRequestIdAreSeparateUnits() { /* A-4' */ }
@Test void filePresenceTurnsWaitingIntoOpenOrResolved() { /* A-5, A-5'' */ }
@Test void recoveredAcrossMidnightHasNoIssueAfterBothDays() { /* A-6 */ }
@Test void earlierFileMissingKeepsWaitingThenResolvesOrOpens() { /* A-6': D 파일 없이 D+1 빈 파일만 → WAITING. (가) D 파일 적재 뒤 대사 → RESOLVED (나) D 파일 없이 기한 경과 뒤 대사 → OPEN */ }
@Test void omittedCancelRowIsExternalMissingOfCancelKey() { /* A-7 */ }
@Test void lateCommittedEntryIsEvaluatedByNextReconcile() { /* A-5''' (가)(나) */ }
@Test void approvalCreatedDirectlyAtMockIsInternalMissingWithoutPaymentId() { /* A-3: Mock 직접 승인 → 적재 → 대사 */ }
@Test void laterDuplicateKeepsOpenAmountMismatch() { /* A-4'': 대사(AMOUNT_MISMATCH OPEN) → 다른 외부 거래 ID 행 적재 → 대사: DUPLICATE_EXTERNAL OPEN, AMOUNT_MISMATCH OPEN 그대로 */ }
@Test void duplicateArrivalResolvesWaitingExternalMissing() { /* A-4''': 대사(EXTERNAL_MISSING WAITING) → 두 행 적재 → 대사: RESOLVED(resolution_ref 있음), DUPLICATE_EXTERNAL OPEN */ }
@Test void recordsOfInterruptedFileAreIgnoredUntilLoaded() { /* I-2: 거래 내역 적재 중단 → 대사는 그 행을 못 봄(EXTERNAL_MISSING WAITING) → 재적재 → 대사: RESOLVED */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*AuthorizationRulesTest' --tests '*AuthorizationReconcileTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS, `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "승인 대사".

---

### Task 12: 매입 대사 (설계 §5.7 매입 대사)

**Files:**
- Create (`settlement.application`): `AcquisitionFacts.java`, `AcquisitionRules.java`, `AcquisitionReconciler.java`. Create (`settlement.infrastructure`): `AcquisitionFactsReader.java`
- Test: `settlement/application/AcquisitionRulesTest.java`, `settlement/application/AcquisitionReconcileTest.java`

**Interfaces:**
- Consumes: Task 5·8·9·10.
- Produces:
  - `record AcquisitionFacts(long entryId, long paymentId, String provider, String entryAction, LocalDate entryDate, RequestView request /*nullable*/, Long cancelEntryIdOnLeg /*같은 Leg의 취소 원장 ID, 없으면 null*/, List<ResultView> results, LocalDate today, int acquisitionDueDays)`.
    - `record RequestView(AcquisitionKind kind, AcquisitionRequestStatus status, String rejectCode, Money amount, boolean sent, boolean unsent)`.
    - `record ResultView(long recordId, String externalAcquisitionId, String kind, Money amount, String status, LocalDate acquisitionDate, boolean precededSubmission)` — 적재 순서(`id` 순).
  - `AcquisitionRules.judge(AcquisitionFacts f) -> Map<IssueType, Verdict>` (순수 함수). `usable` = `precededSubmission`이 거짓인 결과.
    - `UNEXPECTED_ACQUISITION`: (청구가 `NETTED`·`REJECTED`이고 결과가 하나라도 있음) 또는 (`precededSubmission`이 참인 결과가 있음)이면 `Raise(OPEN)`, 아니면 `Clear`.
    - `NOT_ACQUIRED`: 청구가 없거나 `unsent`이거나 `sent`이고 `usable`이 비었으면 `Raise`(오늘 ≤ `entryDate`(원장 영업일) + `acquisitionDueDays`면 `WAITING`, 아니면 `OPEN`). 그 밖은 `Clear`. 근거는 `usable`이 있으면 `SourceRef.of("ACQREC_ID", 첫 usable의 recordId)`, 결과 없이 청구가 `NETTED`·`REJECTED`로 확정돼 풀리는 경우는 `SourceRef.of("ACQREQ", "ACQ-" + entryId)`다.
    - 그 밖의 `Clear`는 근거 null이다.
    - 청구가 `NETTED`·`REJECTED`이고 결과가 있으면 여기서 끝낸다(아래 유형은 맵에 넣지 않는다).
    - `ACQUISITION_REJECTED`: (청구 `REJECTED`이고 결과가 없고, "`PURCHASE`이고 `ALREADY_CANCELED`이고 `cancelEntryIdOnLeg`가 있음"이 아님) 또는 (`sent`이고 `usable`에 `REJECTED`가 있음)이면 `Raise(OPEN)`, 아니면 `Clear`. 매입 전 취소로 풀리는 경우(`PURCHASE`·`ALREADY_CANCELED`·취소 원장 있음)의 근거는 `SourceRef.of("ENTRY", cancelEntryIdOnLeg)`다.
    - `DUPLICATE_ACQUISITION`: `sent`이고 `usable`이 2건 이상이면 `Raise(OPEN)`, 아니면 `Clear`.
    - `sent`이고 `usable`에 `ACQUIRED`가 있을 때만: 그중 첫 건으로 `ACQUISITION_KIND_MISMATCH`(다르면 `Raise`하고 금액·지연은 맵에 넣지 않는다. 같으면 `Clear`), `ACQUISITION_AMOUNT_MISMATCH`(`Raise(OPEN, expected = 청구, actual = 결과)` 또는 `Clear`), `ACQUISITION_LATE`(`acquisitionDate > entryDate`(원장 영업일)이면 `Raise`, 아니면 `Clear`).
  - `AcquisitionReconciler`(`@Order(2)`): `targets.entryIds()`마다 `judge` → `apply(ACQUISITION, SourceRef.of("ENTRY", entryId), …)`. `targets.orphanAcquisitionRecordIds()`마다: 대응 청구(`provider`+`request_id`)가 여전히 없으면 `Raise(OPEN)`, 생겼으면 `Clear(SourceRef.of("ACQREQ", requestId))` — `source_ref = SourceRef.of("ACQREC", provider, externalAcquisitionId)`, 유형 `UNEXPECTED_ACQUISITION`.

- [ ] **Step 1: 실패 테스트**

```java
// AcquisitionRulesTest (표 한 행이 테스트 하나)
@Test void nettedWithoutResultHasNoIssue() {}
@Test void purchaseRejectedAsAlreadyCanceledWithCancelEntryHasNoIssue() { /* Q-6 */ }
@Test void rejectedAsAlreadyCanceledWithoutCancelEntryIsRejectedIssue() { /* Q-6' 앞 절반 */ }
@Test void rejectedIssueClearsWithCancelEntryRef() { /* Q-6' 뒤 절반: Clear의 resolutionRef가 ENTRY:{취소 원장 ID} */ }
@Test void amountOnlyDifferenceRaisesAmountMismatchWithoutLate() { /* M-4: 종류·영업일은 정상, 금액만 다름 → ACQUISITION_AMOUNT_MISMATCH만 */ }
@Test void resultOnNettedOrRejectedRequestIsUnexpectedAndStopsThere() { /* 맵에 KIND·AMOUNT·LATE·DUPLICATE·ACQUISITION_REJECTED 없음 */ }
@Test void noResultIsWaitingUntilDueThenOpen() { /* 청구 없음·unsent·sent 각각 */ }
@Test void notAcquiredClearsWithRequestRefWhenRequestBecomesNettedOrRejected() { /* 결과 없이 NETTED, REJECTED 각각 → Clear의 resolutionRef가 ACQREQ:ACQ-{entryId} */ }
@Test void sentUnknownRequestWithResultIsComparedLikeAccepted() { /* Q-2' */ }
@Test void resultThatPrecededSubmissionIsUnexpectedAndNotUsable() { /* M-3': NOT_ACQUIRED도 기한 규칙대로 Raise */ }
@Test void rejectedResultRaisesRejectedEvenWithAcquiredOne() { /* M-3'': ACQUISITION_REJECTED + DUPLICATE_ACQUISITION */ }
@Test void kindMismatchSkipsAmountAndLate() { /* M-4 */ }
@Test void amountMismatchAndLateAreIndependent() { /* M-6 */ }
@Test void twoResultsAreDuplicateRegardlessOfStatus() {}
// AcquisitionReconcileTest (통합)
@Test void rejectFaultRaisesRejected() { /* M-1 */ }
@Test void delayFaultWaitsThenLate() { /* M-2 */ }
@Test void orphanResultsAreUnexpected() { /* M-3: Mock 직접 청구, 다른 결제사 파일, NETTED 청구의 결과 */ }
@Test void unsentRequestWithUploadedResultStaysUnexpectedInBothOrders() { /* M-3' (가)(나), 시계 고정 */ }
@Test void duplicateArrivingAfterCleanReconcileIsDetected() { /* M-5 */ }
@Test void rejectedAsAlreadyCanceledResolvesAfterCancelRecovery() { /* Q-6': RESOLVED, resolution_ref = ENTRY:{취소 원장 ID} */ }
@Test void amountTamperedResultRaisesOnlyAmountMismatch() { /* M-4: 변조 업로드로 금액만 변경 */ }
@Test void unknownRequestWithLoadedResultHasNoIssueBeforeAndAfterResend() { /* Q-2' */ }
@Test void orphanIssueResolvesWhenRequestAppearsAndEntryUnitTakesOver() { /* ACQREC: RESOLVED(resolution_ref = ACQREQ:{requestId}), ENTRY: UNEXPECTED_ACQUISITION OPEN */ }
@Test void nettedPairAndAlreadyCanceledPairHaveNoIssues() { /* Q-4·Q-6의 대사 쪽: 두 경우 모두 대사 뒤 이슈 0건 */ }
@Test void waitingNotAcquiredResolvesWithRequestRefWhenRequestIsNetted() { /* 청구 CREATED로 대사(NOT_ACQUIRED WAITING) → 취소 뒤 전송 실행으로 NETTED → 대사: RESOLVED, resolution_ref = ACQREQ:ACQ-{entryId} */ }
@Test void rejectedThenAcquiredAndReverseOrderEndTheSame() { /* M-3'': 적재·대사·추가 적재·대사를 두 순서로 → 둘 다 ACQUISITION_REJECTED OPEN, DUPLICATE_ACQUISITION OPEN */ }
@Test void recordsOfEarlierInterruptedFilesAreVisibleAfterLaterImport() { /* I-2'·I-2'': 중단된 A, 이어서 B 적재 → 대사가 A·B의 결과를 모두 평가(NOT_ACQUIRED 없음) */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*AcquisitionRulesTest' --tests '*AcquisitionReconcileTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS, `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "매입 대사".

---

### Task 13: 운영 API (설계 §5.9)

**Files:**
- Create: `src/main/java/com/paymentlab/ops/api/OpsSettlementController.java`, `ops/api/SettlementJobRequest.java`, `ops/application/OpsSettlementService.java`, `ops/application/SettlementIssueView.java`, `SettlementIssuePage.java`, `SettlementJobRunView.java`, `SettlementJobRunPage.java`, `SettlementIssueFilter.java`
- Modify: `ops/api/OpsErrorHandler.java`(`assignableTypes`에 추가), `ops/application/OpsErrorCode.java`, `ops/api/OpsProblems.java`
- Test: `src/test/java/com/paymentlab/ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: `SubmitAcquisitionJob`, `ImportSourceFileJob`, `ReconcileJob`, 저장소 조회(Task 4·8).
- Produces:
  - `OpsErrorCode` 추가와 상태: `SETTLEMENT_JOB_RUNNING` 409, `SETTLEMENT_SOURCE_UNAVAILABLE` 502, `SOURCE_FILE_REJECTED` 400, `ISSUE_NOT_FOUND` 404. `SOURCE_FILE_REJECTED` 본문에는 `reason` 속성(`RejectReason` 이름)을 더한다.
  - `POST /v1/ops/settlement/jobs` 본문 `{jobType, businessDate, provider, reason}` → 200 `JobRunSummary` JSON.
  - `POST /v1/ops/settlement/source-files?type=&source=&businessDate=&reason=`(`Content-Type: text/csv`, 본문 바이트 그대로) → 200 `JobRunSummary` JSON(`inserted`, `duplicates`, `conflicts`).
  - `GET /v1/ops/settlement/job-runs?jobType=&businessDate=&status=&page=&size=` → `SettlementJobRunPage`(최근 시작 순).
  - `GET /v1/ops/settlement/issues?stage=&issueType=&status=&handling=&provider=&from=&to=&page=&size=` → `SettlementIssuePage`(`from`·`to`는 `business_date` 범위, `id` 내림차순). `GET /issues/{id}` → `SettlementIssueView`.
  - `record SettlementIssueView(long id, Long paymentId, String stage, String issueType, String sourceRef, String handling, String status, Long expectedAmount, Long actualAmount, Long difference, String provider, LocalDate businessDate, String detail, Instant firstSeenAt, Instant lastSeenAt, Instant resolvedAt, String resolutionRef)`.
  - 400 `INVALID_REQUEST`: `reason` 없음·공백·200자 초과, `jobType`이 네 값이 아님, `businessDate` 형식 오류·오늘 이후, `SUBMIT_ACQUISITION`·`IMPORT_*`·업로드의 `businessDate`가 오늘, `RECONCILE`에 `provider`가 있음, 그 밖의 작업에 `provider` 없음·설정에 없는 이름, 업로드의 `type`이 두 값이 아님·`source`가 설정에 없는 결제사, 본문이 비었음, `page < 0`·`size`가 1~100 밖. 검증은 실행 기록을 만들기 전에 한다.
  - 크기 초과는 업로드와 내려받기 모두 400 `SOURCE_FILE_REJECTED`, `reason = TOO_LARGE`다(설계 §5.4). 업로드는 본문을 `max-file-bytes + 1`바이트까지만 읽는다.
  - 실행자 = `X-Operator-Id`(기존 `OpsAuthInterceptor.OPERATOR_ATTRIBUTE`).

- [ ] **Step 1: 실패 테스트**

```java
@Test void runsEachJobTypeAndReturnsSummary() {}
@Test void uploadLoadsFileAndReportsCounts() {}
@Test void rejectedUploadIs400WithReason() { /* 꼬리행 불일치 → SOURCE_FILE_REJECTED, reason ROW_COUNT_MISMATCH, import_file REJECTED */ }
@Test void runningJobIs409() {}
@Test void unfinishedDateIs400BeforeCallingMock() { /* I-8 앞: Mock 호출 0회 */ }
@Test void mockRefusalIs502AndRunIsFailed() { /* I-8 뒤: 앱 시계만 앞서게 */ }
@Test void invalidRequestsAre400WithoutRows() { /* 위 400 조건 각각, settlement_job_run 0건 */ }
@Test void unknownProviderIs400WithoutRows() { /* Review Focus 4 */ }
@Test void oversizedOrEmptyUploadIs400() { /* Review Focus 5: 초과는 SOURCE_FILE_REJECTED·TOO_LARGE, 빈 본문은 INVALID_REQUEST. 둘 다 import_file·settlement_job_run 0건 */ }
@Test void oversizedDownloadIs400NotBadGateway() { /* IMPORT_* 작업의 내려받기가 상한 초과 → 400 SOURCE_FILE_REJECTED·TOO_LARGE */ }
@Test void issuesAreFilteredAndExposeSourceRefAndHandling() { /* O-1 */ }
@Test void unknownIssueIs404() {}
@Test void jobRunsListShowsOperatorReasonAndSummary() {}
@Test void settlementApiRequiresOpsToken() { /* 401 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*OpsSettlementApiTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 예외 대응: `SettlementJobRunningException` → 409, `SettlementSourceUnavailableException` → 502, `SourceFileRejectedException` → 400.
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "정산 운영 API: 작업 실행, 원천 업로드, 이슈·실행 조회".

---

### Task 14: 인수 테스트와 문서 (설계 §6, §8)

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/SettlementAcceptanceTest.java`
- Modify: `docs/spec/decisions.md`, `README.md`

**Interfaces:**
- Consumes: Task 1~13 전부. 작업은 운영 API(`MockMvc`)로 실행한다.

- [ ] **Step 1: 실패 테스트** — 모든 테스트는 끝에서 `LedgerSnapshot.assertUnchangedSince`와 기존 `PointInvariants.check`를 부른다.

```java
@Test void s1_pdfExampleNetAcquisitionIs210000() { /* D에 100,000 + 110,000 + 30,000(취소). D+1에 ①~④ → PURCHASE ACCEPTED 2, 30,000 쌍 NETTED, ACQUIRED 2건 합 210,000, 이슈 0건 */ }
@Test void t09c_droppedAcquisitionWaitsThenOpens() { /* D+1 대사 NOT_ACQUIRED WAITING, D+2 대사 OPEN(같은 행, first_seen_at 유지) */ }
@Test void t09d_duplicateAcquisitionRowIsReported() { /* 변조 업로드 → DUPLICATE_ACQUISITION OPEN, 다른 이슈 없음 */ }
@Test void t09e_omittedTransactionRowIsExternalMissing() { /* EXTERNAL_MISSING OPEN 1건, 다른 이슈 없음 */ }
@Test void q1_cancelNextDayBecomesRefundOfNextDay() { /* PURCHASE ACCEPTED(D), REFUND ACCEPTED(D+1), 둘 다 ACQUIRED, 이슈 0건 */ }
@Test void q10_requestAcceptedADayLateIsLoadedByDailyOrderAsLate() { /* D+1 ①에서 Mock 미도달 UNKNOWN → D+2의 ①~④만으로 NOT_ACQUIRED RESOLVED, ACQUISITION_LATE OPEN */ }
@Test void q10b_requestAcceptedAfterFileWasFetchedIsLoadedNextDay() { /* Q-10': D+1 ③ 뒤에 Mock이 접수(매입 영업일 D) → D+2의 ③이 D 파일을 다시 받아 적재, NOT_ACQUIRED RESOLVED, ACQUISITION_LATE 없음 */ }
@Test void f1_missingFileAndLostApprovalNeverShowsZeroIssues() { /* F-1 전체: SOURCE_FILE_MISSING WAITING → OPEN → RESOLVED, 그리고 INTERNAL_MISSING OPEN */ }
@Test void q7_compositeAndCompensatedPaymentsRequestOnlyCardEntries() { /* 포인트 원장 청구 0건, 복합결제는 카드 금액만, 보상 취소 건은 NETTED 또는 PURCHASE+REFUND */ }
```

- [ ] **Step 2: 실패 확인 후 통과** — `./gradlew --offline :test --tests '*SettlementAcceptanceTest'`. 실패하면 원인이 된 Task의 코드를 고치고 그 Task의 테스트를 더한다(인수 테스트에서만 잡힌 결함을 인수 테스트로만 덮지 않는다).
- [ ] **Step 3: 문서** — 설계 §8의 항목을 그대로 반영한다. `decisions.md`에 "Phase 4a 정산 대사 결정" 절과 "HTTP 응답 코드" 표의 네 줄(409, 502, 400 `SOURCE_FILE_REJECTED`, 404 `ISSUE_NOT_FOUND`), 구현하면서 설계와 달리 정한 것(`settlement_job_lock` 테이블, `SOURCE_FILE_REJECTED`·`ISSUE_NOT_FOUND` 코드, 정산 결제사 목록을 읽는 방식). README에 일별 실행 순서, 운영 API `curl` 예시(작업은 동기로 실행되어 입력이 크면 응답이 늦고, 비동기·스케줄 실행은 4c라는 한계 포함), 이슈 유형 표(유형, 단계, 처리 구분, 뜻, 대응), 파일 형식, 영업일 시간대·시계 전제, "포인트 이상 예약 대조" 절의 대사 이슈 안내.
- [ ] **Step 4: 전체 회귀** — `./gradlew --offline :mock-gateway:test :test --rerun-tasks` PASS(기존 T01~T08 포함).
- [ ] **Step 5: 커밋** — "Phase 4a 인수 테스트(T09 승인·매입 부분)와 결정 기록·README".
