# Phase 4b 지급 그룹·지급 예정·은행 입금 적재·수수료·입금 대사 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Mock 결제사가 매입을 지급 그룹으로 묶어 지급 예정 파일을 내고(내보내면 영업일이 닫힌다), 앱이 지급 예정·은행 입금 파일을 적재해 지급 대상액·수수료·입금액을 따로 비교한 이슈를 남기도록 구현해 T09의 입금 부분을 검증한다.

**Architecture:** 4a의 구조를 그대로 잇는다. 원천 4종은 같은 적재기(`SourceFileImporter`)가 유일 키로 멱등하게 넣고, 대사는 단위를 모아 단계별 재조정기(`StageReconciler`)를 순서대로 돌린다. 4b는 단계 하나(`DepositReconciler`, 입금)와 단위 둘(지급 그룹, 입금 한 건)을 더한다. 판정은 DB 없이 검증할 수 있는 순수 규칙(`DepositRules.judgeGroup`)이고, 그룹의 값을 읽는 코드(`PayoutGroupFactsReader`)를 대사와 조회 API가 함께 쓴다. Mock은 "마지막으로 닫힌 영업일" 한 값과 접수를 행 잠금으로 직렬화한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Spring Data JPA(Hibernate 7), `JdbcTemplate`, `RestClient`, Testcontainers, JUnit 5, AssertJ, MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-25-phase4b-payout-deposit-design.md`(이하 "설계", 커밋 `10f3836`). 앞 단계는 `docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md`(이하 "4a 설계")다. 각 Task는 표시한 절을 함께 읽는다. 이 설계서는 Codex 리뷰 3회에서 PASS를 받지 못했다(3회차의 중간 지적 2건은 고쳤으나 재검증하지 않았다). 구현 중 설계와 코드가 어긋나거나 설계가 판정을 정하지 않은 경우를 만나면 추측하지 말고 Task를 멈추고 보고한다.

## Global Constraints

- 4a 계획(`docs/superpowers/plans/2026-12-24-phase4a-reconciliation.md`)의 Global Constraints를 그대로 따른다(한국어 주석·커밋, 패키지 의존, settlement는 결제·포인트 테이블에 쓰지 않음, 외부 호출 중 트랜잭션 금지, 잠금 순서, `RunGuard.requireOwned`·`saveProgress`, 로그 금지 항목, UTC `DATETIME(6)`, 고정 sleep 금지, `./gradlew --offline`, 훅 빈 방식). 아래는 4b가 바꾸거나 더하는 것이다.
- CSV 머리행은 항목 다섯 개다: `HEADER,{type},{source},{businessDate},{FINAL|PARTIAL}`. `PARTIAL`은 `ACQUISITIONS`만 가능하다. 네 항목 머리행은 `HEADER_MISMATCH`다.
- 금액: 판정 결과(`Verdict`)와 이슈의 금액은 부호 있는 `Long`이다(Task 3). 지급 순액·순매입액은 음수일 수 있다. 엔티티의 양수 금액(`amount`, `fee_amount`)은 `Money`, 지급 순액은 `long`이다. 금액의 범위는 `long` 전체이고 새 상한을 두지 않는다.
- 합산은 **정확한 전체 합**으로 계산한다. 부호가 섞인 값(순매입액, 지급 순액)은 순서대로 `Math.addExact`를 하면 최종 합이 범위 안인데도 중간값만 넘칠 수 있다. `BigInteger`(또는 SQL의 `DECIMAL` 합)로 전부 더한 뒤 `long` 범위인지 본다. 차이는 `Math.subtractExact`다. 앱의 대사에서 최종 값이 넘치면 예외를 밖으로 던지지 않고 설계 5.7 "넘침"의 결과(금액 칸을 비우고 `detail = AMOUNT_OVERFLOW`, 또는 `difference`만 비움)를 낸다.
- 수수료 = `BigDecimal.valueOf(net).multiply(rate).setScale(0, RoundingMode.DOWN)`, 그룹마다 한 번. 순매입액이 0 이하면 0.
- 기한: `PAYOUT_MISSING`·`PAYOUT_UNVERIFIED`는 "그룹의 가장 이른 매입 영업일 + `settlement.pending-due-days`"를 오늘이 넘으면 경과. `NOT_DEPOSITED`·`DEPOSIT_SHORT`는 오늘 > `expected_date`면 경과.
- 대기가 될 수 있는 유형(`PAYOUT_MISSING`, `PAYOUT_UNVERIFIED`, `NOT_DEPOSITED`, `DEPOSIT_SHORT`)은 지급 예정이 있으면 항상 평가한다. 건너뛰는 것은 `PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`뿐이다.
- `source_ref`: 지급 그룹 `PAYOUT:{provider}:{payoutGroupId}`, 입금 `DEPOSIT:{bankAccountRef}:{bankTransactionId}`, 상충 `SRC:PAYOUTS:{provider}:{payoutGroupId}:{fileId}:{lineNo}`·`SRC:DEPOSITS:{bankAccountRef}:{bankTransactionId}:{fileId}:{lineNo}`. `stage`는 모두 `DEPOSIT`.
- `payoutRef` = `{provider}:{payoutGroupId}`, 요소 안의 `%`→`%25`, `:`→`%3A`. 비교는 바이트 일치.
- 입금 단위 이슈와 입금 파일의 `SOURCE_CONFLICT`는 `provider`를 비운다(NULL).
- Mock 매입 영업일 = max(요청 `businessDate`, 접수 시각의 Mock 영업일 − 1일, 마지막으로 닫힌 영업일 + 1일) + `DELAY` 일수. 닫힌 적이 없으면 셋째 항은 없다.
- 응답 코드: 404 `PAYOUT_GROUP_NOT_FOUND`를 더한다. 나머지는 4a와 같다.
- 4a 테스트 수정 원칙(설계 6장 "4a 회귀"): 준비 단계에 ③(`IMPORT_PAYOUTS`)을 넣는 것, 기대에 `stage = DEPOSIT` 이슈를 더하는 것, 이 계획이 이름을 적은 변경만 허용한다. 승인·매입·내부 단계 이슈의 유형·상태·건수 기대는 바꾸지 않는다. 고친 테스트는 Task 10이 결정 기록에 적을 수 있게 커밋 메시지 본문에 테스트 이름을 남긴다.
- 각 Task가 이름을 적은 기존 테스트 수정은 확인한 것들이고 전부라는 보장이 없다. 그 Task의 변경 때문에 깨지는 다른 기존 테스트를 만나면, 위 원칙의 허용 범위(파일 형식·타입 변경에 따른 픽스처와 호출부, 준비 단계의 지급 예정 적재, 입금 단계 기대 추가) 안에서 고치고 커밋 본문에 적는다. 범위 밖(승인·매입·내부 단계의 기대를 바꿔야 통과한다)이면 고치지 말고 멈추고 보고한다.
- Mock과 앱의 파일 형식은 Task 2 한 커밋에서 함께 바뀐다. 각 Task가 끝날 때 `./gradlew --offline :test :mock-gateway:test` 전체가 통과해야 한다.

## Review Focus

1. 지급 예정 파일의 `netAmount`가 `-0`, `+5`, `007`, `1.0`, `1e3`인 행, 꼬리행 합계가 음수인 정상 파일 → 앞의 다섯은 파일 전체 거부, 마지막은 정상 적재. → Task 4 `rejectsMalformedSignedAmounts`, `acceptsNegativeAmountSum`.
2. `payoutRef`가 빈 요소(`A:`), 요소 셋(`A:B:C`), 잘못된 이스케이프(`A:%ZZ`), 255자인 입금 → 파일은 적재되고 대사가 `UNMATCHED_DEPOSIT`으로 올린다. 예외로 대사가 실패하지 않는다. → Task 4 `payoutRefParseRejectsMalformedWithoutThrowing`, Task 8 `malformedPayoutRefIsUnmatchedNotFailure`.
3. 활성 수수료 정책 버전이 하나도 없는 DB(운영자가 비활성으로 바꿈) → 대사는 성공하고 평가한 그룹마다 `FEE_MISMATCH`(`NO_FEE_RULE`). → Task 5 `noActiveVersionMeansNoRuleForEveryProvider`, Task 8 `noActivePolicyRaisesFeeMismatchNotFailure`.
4. 지급 그룹 조회에 설정에 없는 결제사, 빈 `payoutGroupId`, 65자 ID, `/`·`%`·공백이 든 ID → 앞의 셋은 400 또는 404, 마지막은 정상 조회. 500이 아니다. → Task 9 `groupLookupRejectsBadParametersAndAcceptsOddIds`.
5. 입금 업로드의 `source`가 계좌 참조와 대소문자만 다름, 앞뒤 공백이 붙음 → 400, `import_file`·`settlement_job_run` 0건. → Task 4 `depositSourceMustMatchAccountRefExactly`.

---

### Task 1: Mock 영업일 닫기, 지급 그룹, 지급 예정 파일 (설계 §5.2, §6 C-1~C-6)

**Files:**
- Create: `mock-gateway/src/main/resources/db/migration/V4__mock_payout.sql`, `mock-gateway/src/main/java/com/mockpg/PayoutStore.java`, `PayoutPolicy.java`
- Modify: `AcquisitionStore.java`(매입 영업일 셋째 항, 그룹 배정, 닫힘 읽기), `SettlementFileController.java`(`payouts`, HEAD 405, `no-store`), `SettlementCsv.java`(최종본 표시를 받는 `write` 추가), `StoreHooks.java`, `AdminController.java`, `ResetAdminController.java`, `mock-gateway/src/main/resources/application.yml`
- Test: `mock-gateway/src/test/java/com/mockpg/PayoutCloseTest.java`, `PayoutPolicyTest.java`, `MockMigrationTest.java`(신규), 기존 `SettlementFileControllerTest.java`(`unknownTypeIs404AndInvalidDateIs400`이 미지원 종류로 `payouts`를 쓴다. `unknown`으로 바꾼다)

**Interfaces:**
- Produces:
  - V4: `mock_settlement_close(id TINYINT PK CHECK (id = 1), closed_through DATE NULL)`에 행 1개(`closed_through = NULL`). `mock_payout_group(payout_group_id VARCHAR(64) bin PK, merchant_id VARCHAR(32) bin, acquisition_date DATE, gross_amount BIGINT NULL, fee_amount BIGINT NULL, net_amount BIGINT NULL, expected_date DATE NULL, closed_at DATETIME(6) NULL, UNIQUE (merchant_id, acquisition_date))`. `mock_acquisition`에 `payout_group_id VARCHAR(64) bin NULL` 추가. 이미 있는 `result_status = 'ACQUIRED'` 행은 V4가 (`merchant_id` 바이트, `acquisition_date`)마다 그룹 행을 만들어(`payout_group_id = CONCAT('MIG-PG-', UUID())`) 연결한다. 설계 5.2는 모든 `ACQUIRED` 결과에 그룹을 요구하고, 그룹이 빈 `ACQUIRED` 행은 Task 2의 앱 파서가 거부한다.
  - `PayoutPolicy`(`mockpg.payout-delay-days` 기본 2·0 이상, `mockpg.fee-rate` 기본 0.015·0 이상 1 미만. 어긋나면 생성자에서 `IllegalArgumentException`으로 기동 실패): `long feeOf(long grossAmount)`(0 이하면 0), `LocalDate expectedDate(LocalDate acquisitionDate)`.
  - `PayoutStore`:
    - `LocalDate lockClosedThroughShared()`: 호출자의 트랜잭션 안에서 `SELECT closed_through ... FOR SHARE`. 없으면 null.
    - `String groupId(String merchantId, LocalDate acquisitionDate)`: 호출자의 트랜잭션 안에서 그룹 행을 찾거나 만든다. ID는 `providerId + "-PG-" + UUID`. 동시 생성의 유일 키 위반은 다시 조회해 돌려준다.
    - `void close(LocalDate businessDate)`: 자기 트랜잭션. 닫힘 행을 `FOR UPDATE`로 잠그고, 기존 값이 null이거나 더 이르면 `acquisition_date ≤ businessDate`이고 `closed_at IS NULL`인 그룹마다 `gross_amount`(그 그룹의 `result_status = 'ACQUIRED'` 접수의 `PURCHASE` 합 − `REFUND` 합), `fee_amount`, `net_amount`, `expected_date`, `closed_at`을 저장한 뒤 `closed_through`를 올린다. 그룹 안의 합산이 `long`을 넘거나, 이번에 닫는 영업일 가운데 하루의 그룹 순액 합(그날 지급 예정 파일의 꼬리행 합계)이 `long`을 넘으면 `ArithmeticException`으로 롤백한다(컨트롤러는 500). 파일을 만들 때의 합계 넘침이 닫기 커밋 뒤에 생기지 않게 닫기 트랜잭션 안에서 확인한다. 닫기의 두 확인과 `SettlementCsv.write`의 꼬리행 합계는 모두 Global Constraints의 "정확한 전체 합"으로 계산한다(`write`의 순차 `Math.addExact`를 바꾼다).
    - `LocalDate closedThrough()`, `List<PayoutGroup> closedGroups(LocalDate acquisitionDate)`(`payout_group_id` 순), `void reset()`(그룹을 지우고 `closed_through = NULL`).
    - `record PayoutGroup(String payoutGroupId, String merchantId, LocalDate expectedDate, long netAmount, long feeAmount)`.
  - `AcquisitionStore.decide`: 원승인 잠금 뒤, 접수 판정 전에 `lockClosedThroughShared()`를 부르고 `hooks.afterClosedThroughRead(requestId)`를 부른다. 매입 영업일은 Global Constraints의 식이다. `result_status = 'ACQUIRED'`로 기록하는 접수는 `groupId(merchantId, acquisitionDate)`를 `payout_group_id`에 넣는다(`DROP`·`REJECT`는 NULL, `DELAY`는 밀린 날짜의 그룹). 잠금 순서는 `mock_authorization` 행 → 닫힘 행(공유)이고 `close`는 닫힘 행만 잠근다.
  - `StoreHooks.afterClosedThroughRead(String requestId)`(no-op).
  - `GET /v1/settlement-files/payouts?businessDate=X`: 형식 오류 400, X가 끝나지 않았으면 409 `BUSINESS_DATE_NOT_ENDED`(둘 다 닫지 않음), 아니면 `close(X)` 뒤 200. 머리행 `HEADER,PAYOUTS,{providerId},{X},FINAL`, 컬럼 `payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status`, 행은 `closedGroups(X)`(`currency = KRW`, `status = SCHEDULED`), 꼬리행 합계는 `netAmount` 합. 합산 넘침은 500이고 닫히지 않는다.
  - `/v1/settlement-files/{type}`의 HEAD는 세 종류 모두 405(`InquiryController`의 방식), GET 응답은 모두 `Cache-Control: no-store`.
  - `SettlementCsv.write(String type, String source, LocalDate businessDate, String completeness, List<String> columns, List<Line> lines)`: 머리행 다섯 항목. 기존 네 항목 `write`는 Task 2가 지운다.
  - `/admin/stats`에 `closedThrough`(`YYYY-MM-DD` 또는 null), `/admin/reset`이 `PayoutStore.reset()`을 부른다.

- [ ] **Step 1: 실패 테스트**

```java
// PayoutCloseTest
@Test void exportingPayoutsClosesThatDayAndEarlier() { /* C-1: payouts(D) → stats.closedThrough = D. payouts(D−2)를 다시 요청해도 D 그대로 */ }
@Test void acquisitionDateIsLatestOfThreeTerms() { /* C-1, 항마다 단독으로 최댓값인 입력: (가) 닫힘 없음·시계 D+1·요청 D+2 → D+2(Mock은 요청 영업일을 검증하지 않는다) (나) 닫힘 없음·시계 D+3·요청 D → D+2 (다) D 닫힘·시계 D+1·요청 D → D+1. 그리고 4a와 같은 경우: 닫힘 없음·시계 D+1·요청 D → D */ }
@Test void delayFaultAddsDaysOnTopAndGroupFollows() { /* D 닫힘, DELAY 1 → D+2, payout_group_id는 D+2 그룹 */ }
@Test void closedFilesAreByteStable() { /* C-2: payouts(D)·acquisitions(D)를 두 번 받아 같은 바이트. 그 사이 요청 D의 새 접수는 D+1로 간다 */ }
@Test void closedGroupSurvivesPolicyChange() { /* C-2: 닫은 뒤 feeRate 0.02·delay 5인 PayoutPolicy로 새로 만든 PayoutStore가 같은 DB에서 같은 closedGroups(D)를 돌려준다 */ }
@Test void closeWaitsForInFlightAcceptance() { /* C-3: afterClosedThroughRead에서 다른 스레드로 payouts(D)를 보내고 future.get(1s)가 TimeoutException인지 확인한 뒤 반환. 접수 응답 뒤 닫기가 끝나고, 그 접수의 acquisition_date가 D이며 닫기가 돌려준 파일의 netAmount 합에 그 금액이 들어 있다 */ }
@Test void unfinishedDayIs409AndDoesNotClose() { /* C-4 */ }
@Test void headIs405AndDoesNotClose() { /* C-4: HEAD payouts(D) → 405, 이어서 요청 D 접수 → D. 세 type 모두 405 */ }
@Test void responsesAreNoStore() { /* 세 type의 GET */ }
@Test void groupMath() { /* C-5: PURCHASE 100,000 + 110,000, REFUND 30,000 → gross 180,000, fee 2,700, net 177,300, expected D+2 */ }
@Test void dropAndRejectAreNotInGroup() { /* C-5, M-1: 그 둘만 있는 영업일은 payouts에 행이 없다 */ }
@Test void refundOnlyGroupIsNegativeWithZeroFee() { /* C-5 */ }
@Test void feeIsFlooredOnceOnGroupSum() { /* F-1: 11,111 × 3 → fee 499 */ }
@Test void merchantsDifferingOnlyInCaseAreSeparateGroups() { /* C-5 */ }
@Test void emptyDayHasHeaderAndTrailerOnly() { /* HEADER,PAYOUTS,A,{D},FINAL / TRAILER,0,0 */ }
@Test void negativeNetAmountSumInTrailer() {}
@Test void groupSumOverflowIs500AndDoesNotClose() { /* 한 그룹의 두 건이 Long.MAX_VALUE를 넘김 → 500, closedThrough 불변 */ }
@Test void fileSumOverflowAcrossGroupsIs500AndDoesNotClose() { /* 가맹점이 다른 두 그룹이 각각은 범위 안이고 순액 합만 넘침 → 500, closedThrough 불변, 두 그룹 모두 closed_at NULL */ }
@Test void mixedSignTotalsThatFitAreExported() { /* 한 그룹의 PURCHASE·PURCHASE·REFUND가, 그리고 한 영업일의 세 그룹 순액이, 앞의 둘만 더하면 넘치지만 전체 합은 범위 안 → 200, 닫힘, 값과 꼬리행 합계가 정확한 합 */ }
@Test void resetClearsClosedDayAndGroups() { /* C-6 */ }
@Test void resendAfterCloseReturnsFirstAcquisitionDate() { /* C-6 */ }
// MockMigrationTest: MockDatabaseTest의 MySQL에 새 스키마를 만들어 Flyway를 target "3"까지 돌리고 행을 넣은 뒤 끝까지 돌린다
@Test void v4AssignsGroupsToExistingAcquiredRows() { /* 같은 가맹점·영업일의 ACQUIRED 두 행은 같은 그룹, 다른 영업일은 다른 그룹, REJECTED·NONE 행은 NULL */ }
// PayoutPolicyTest
@Test void invalidSettingsFailStartup() { /* delay −1, rate −0.01, rate 1 */ }
@Test void feeOfNonPositiveIsZero() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :mock-gateway:test --tests '*PayoutCloseTest' --tests '*PayoutPolicyTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `./gradlew --offline :mock-gateway:test :test` 전체 PASS. `payouts`를 요청하는 기존 테스트는 위에서 고친 하나뿐이고, 그 밖의 기존 테스트는 아무것도 닫지 않으므로 매입 영업일이 4a와 같다.
- [ ] **Step 5: 커밋** — "Mock 영업일 닫기, 지급 그룹, 지급 예정 파일".

---

### Task 2: V10 스키마와 파일 형식 변경 (설계 §5.3, §5.4 머리행·`ACQUISITIONS`, §5.2 파일 표)

**Files:**
- Create: `src/main/resources/db/migration/V10__payout_deposit.sql`, `src/main/java/com/paymentlab/settlement/domain/Completeness.java`
- Modify (Mock): `SettlementFileController.java`, `SettlementCsv.java`
- Modify (앱): `settlement/application/SourceFileParser.java`, `ParsedSourceFile.java`, `SourceFileImporter.java`, `settlement/domain/ImportFile.java`, `AcquisitionRecord.java`, `settlement/infrastructure/ImportFileRepository.java`(네이티브 `insert`)
- Test: `src/test/java/com/paymentlab/settlement/infrastructure/SettlementMigrationTest.java`(신규), `SettlementSchemaTest.java`, `SourceFileParserTest.java`, `SourceFileImporterTest.java`, `ReconcileTargetsTest.java`, `AcquisitionReconcileTest.java`, `SettlementJobRunnerTest.java`, Mock의 `SettlementFileControllerTest.java`·`SettlementCsvTest.java`·`AcquisitionFaultTest.java`, `support/IntegrationTest.java`(정리 목록)

**Interfaces:**
- Consumes: Task 1의 `PayoutStore.closedThrough()`, `SettlementCsv.write(..., completeness, ...)`, `mock_acquisition.payout_group_id`.
- Produces:
  - V10, 이 순서로:
    1. `ALTER TABLE import_file ADD CONSTRAINT chk_import_file_v10_no_loading CHECK (status <> 'LOADING')`. `LOADING` 행이 있으면 여기서 실패하고 아무것도 바뀌지 않는다. 바로 다음 문장으로 이 제약을 지운다.
    2. `import_file.completeness VARCHAR(8) NULL` 추가 → `REJECTED`가 아닌 행을 `TRANSACTIONS`는 `FINAL`, `ACQUISITIONS`는 `PARTIAL`로 채움 → `CHECK ((status = 'REJECTED' AND completeness IS NULL) OR (status <> 'REJECTED' AND completeness IS NOT NULL AND completeness IN ('FINAL','PARTIAL')))`. `IS NOT NULL`이 없으면 NULL일 때 식이 UNKNOWN이 되어 CHECK를 통과한다.
    3. `acquisition_record`에 `original_ext_tx_id VARCHAR(64) bin NULL`, `payout_group_id VARCHAR(64) bin NULL`, `INDEX (provider, payout_group_id)`.
    4. `payout_record(id, provider VARCHAR(16) bin, payout_group_id VARCHAR(64) bin, merchant_id VARCHAR(32) bin, business_date DATE, expected_date DATE, net_amount BIGINT, fee_amount BIGINT CHECK (fee_amount >= 0), currency CHAR(3) CHECK (currency = 'KRW'), status VARCHAR(16), import_file_id FK, line_no, UNIQUE (provider, payout_group_id), INDEX (provider, business_date))`.
    5. `deposit_record(id, bank_account_ref VARCHAR(32) bin, bank_transaction_id VARCHAR(64) bin, payout_ref VARCHAR(255) bin, actual_date DATE, amount BIGINT CHECK (amount > 0), import_file_id FK, line_no, UNIQUE (bank_account_ref, bank_transaction_id), INDEX (payout_ref))`.
    6. `settlement_policy_version(version VARCHAR(32) PK, active BOOLEAN, created_at DATETIME(6), active_marker 생성 컬럼 + UNIQUE)`(V5의 `route_policy_version`과 같은 방식), `settlement_fee_rule(version FK, provider VARCHAR(16) bin, fee_rate DECIMAL(7,6) CHECK (fee_rate >= 0 AND fee_rate < 1), PK (version, provider))`. 시드: 버전 `'1'` 활성, `A`·`B` 모두 `0.015000`.
  - `enum Completeness { FINAL, PARTIAL }`.
  - `ParsedSourceFile`에 `Completeness completeness` 추가. `AcquisitionRow(int lineNo, String externalAcquisitionId, String requestId, String kind, String originalExtTxId, long amount, String status, String rejectCode, Instant acquiredAt, LocalDate acquisitionDate, String payoutGroupId)`.
  - `SourceFileParser`: 머리행은 `["HEADER", type, source, businessDate, FINAL|PARTIAL]`이어야 한다. 항목 수가 다르거나 다섯째가 두 값이 아니거나 `TRANSACTIONS`인데 `PARTIAL`이면 `HEADER_MISMATCH`. 매입 결과 컬럼 이름 행은 `externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,acquisitionDate,payoutGroupId`. `originalExtTxId`는 1\~64자 필수, `payoutGroupId`는 `ACQUIRED`면 1\~64자 필수이고 `REJECTED`면 빈 값(어긋나면 `MALFORMED_ROW`).
  - `ImportFile.completeness()`(`Completeness`, `REJECTED`면 null). 행은 엔티티가 아니라 `ImportFileRepository.insert`(네이티브 INSERT)가 만든다. `insert`에 `@Param("completeness") String completeness`를 더하고, `SourceFileImporter.create(...)`에 `Completeness` 인자를 더해 `LOADING`으로 만들 때는 파싱한 값을, `REJECTED`로 만들 때는 null을 넘긴다.
  - `AcquisitionRecord`: 생성자의 `precededSubmission` 뒤, `importFileId` 앞에 `String originalExtTxId, String payoutGroupId`를 더한다. 접근자 `originalExtTxId()`, `payoutGroupId()`. `differingFields`의 끝에 두 인자를 더해 이름 `originalExtTxId`, `payoutGroupId`로, 기존 필드들 뒤에 이 순서로 비교한다.
  - Mock: `transactions`는 `FINAL`. `acquisitions`는 `closedThrough()`를 **먼저** 읽고 그 값이 요청 영업일 이상이면 `FINAL`, 아니면 `PARTIAL`로 쓴 뒤 행을 읽는다. 컬럼은 위 순서이고 `originalExtTxId = mock_acquisition.original_ext_tx_id`, `payoutGroupId`는 `ACQUIRED` 행만. 네 항목 `SettlementCsv.write`를 지운다.
  - `IntegrationTest.TABLES_IN_DELETE_ORDER`에 `deposit_record`, `payout_record`를 `import_file` 앞에 넣는다. 정책 두 테이블은 지우지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementMigrationTest: IntegrationTest의 MySQL에 새 스키마를 만들고 Flyway를 직접 돌린다(target "9" → 데이터 삽입 → 전체)
@Test void v10FailsAndChangesNothingWhenLoadingFileExists() { /* FlywayException, import_file에 completeness 컬럼 없음. 그 행을 LOADED로 바꾸고 repair() 뒤 다시 돌리면 성공 */ }
@Test void v10FillsCompletenessOfExistingFiles() { /* TRANSACTIONS LOADED → FINAL, ACQUISITIONS LOADED → PARTIAL, REJECTED → NULL */ }
@Test void v10SeedsOneActivePolicyWithBothProviders() {}
// SettlementSchemaTest
@Test void completenessIsRequiredUnlessRejected() { /* LOADING·NULL 삽입 실패, LOADED·NULL 삽입 실패, REJECTED·FINAL 삽입 실패, REJECTED·NULL 성공 */ }
@Test void onlyOnePolicyVersionCanBeActive() {}
@Test void payoutAndDepositKeysAreUniqueAndCaseSensitive() {}
// SourceFileParserTest (기존 픽스처의 머리행을 다섯 항목으로 고친다)
@Test void fourFieldHeaderIsHeaderMismatch() { /* L-3 */ }
@Test void unknownCompletenessIsHeaderMismatch() { /* L-3 */ }
@Test void partialTransactionsFileIsRejected() {}
@Test void acquisitionRowsCarryOriginalAndGroup() {}
@Test void rejectsMissingOriginalOrMisplacedGroupId() { /* 빈 originalExtTxId, ACQUIRED인데 그룹 없음, REJECTED인데 그룹 있음, 65자 */ }
// SourceFileImporterTest
@Test void completenessIsStoredAndRejectedFileHasNone() { /* L-3: REJECTED 행이 남고 completeness NULL */ }
@Test void partialThenFinalOfSameRowsAreTwoFilesAndNoNewRecords() { /* L-5 */ }
@Test void laterFinalWithExtraRowInsertsOnlyThatRow() { /* L-5 */ }
@Test void finalAfterPartialWithNewAcceptanceInsertsOnlyNewAcquisitionRows() { /* 4a I-5를 매입 결과로: PARTIAL(행 1) 적재 → FINAL(같은 행 + 새 행) 적재. inserted 1, duplicates 1, conflicts 0, import_file 2건 */ }
@Test void finalOmittingEarlierRowKeepsTheRecord() { /* L-5 */ }
@Test void differingOriginalOrGroupIsConflict() {}
// Mock SettlementFileControllerTest
@Test void acquisitionsFileIsPartialBeforeCloseAndFinalAfter() { /* C-2 */ }
@Test void acquisitionRowsCarryOriginalAndGroupOnlyWhenAcquired() { /* REJECT 장애 행은 payoutGroupId 빈 값 */ }
@Test void transactionsFileIsAlwaysFinal() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementMigrationTest' --tests '*SourceFileParserTest' :mock-gateway:test --tests '*SettlementFileControllerTest'` → 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 기존 테스트에서 함께 고칠 것:
  - 머리행을 손으로 쓰는 픽스처(`SourceFileParserTest`, `SourceFileImporterTest`, `CsvTamperTest`, `SettlementSupportTest`)를 다섯 항목·새 컬럼으로. 4a의 I-4("머리행 항목 수가 다른 파일")는 넷과 여섯 항목으로 확인한다.
  - `import_file`에 SQL로 직접 넣는 픽스처에 `completeness`를 더한다: `ReconcileTargetsTest`(80행 부근), `SettlementSchemaTest`(35행 부근, 상태 `IMPORTING`), `SettlementJobRunnerTest`(508행 부근, 상태 `PROCESSING`). 셋 다 `FINAL`을 넣는다.
  - `AcquisitionRecord` 생성자를 직접 부르는 `ReconcileTargetsTest`(97행 부근)에 두 인자를 더한다.
  - `AcquisitionReconcileTest`가 매입 결과 행을 필드 8개로 만들고 금액을 3번 칸으로 다루는 곳(59, 121\~123, 463행 부근)을 10개 필드·4번 칸으로 고친다. `originalExtTxId`에는 그 청구의 실제 원승인 외부 거래 ID를 넣는다(Task 6에서 기존 판정이 유지되어야 한다). `ACQUIRED` 행의 `payoutGroupId`는 Mock 파일을 고쳐 쓰는 경우 Mock의 값을 그대로 두고, 손으로 만드는 행은 `G-{영업일}`처럼 정한다.
  - Mock `AcquisitionFaultTest`(128\~131, 146행 부근)의 CSV 문자열 단언을 새 컬럼 순서로 고친다.
  - `SourceFileImporterTest`의 시각 경계 테스트(324, 333, 335, 348행 부근)는 `row.set(6, time)`으로 `acquiredAt`을 바꾼다. 새 형식에서 `acquiredAt`은 7번 칸이다.
  - `SourceFileImporterTest.conflictsOfDifferentSourceTypesAndColonIdsDoNotCollide`(299\~315행 부근)는 `ACQUIRED` 행에 같은 외부 매입 ID의 `REJECTED` 행을 올리고 `detail`을 정확히 단언한다. 새 형식에서는 두 행의 `payoutGroupId`가 반드시 다르므로(`REJECTED`는 빈 값) 기대가 `"requestId, kind, status, rejectCode, acquiredAt, payoutGroupId"`가 된다. 두 행의 `originalExtTxId`는 같게 둔다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test :mock-gateway:test` 전체 PASS. 인수 테스트의 이슈 기대는 이 Task에서 바뀌지 않는다(아무도 닫지 않으므로 매입 결과 파일은 `PARTIAL`이고 입금 단계는 아직 없다).
- [ ] **Step 5: 커밋** — "V10 스키마와 원천 파일 형식 변경: 최종본 표시, 원승인 ID, 지급 그룹 ID".

---

### Task 3: 이슈의 부호 있는 금액 (설계 §3, §5.7 "넘침"의 셋째 항)

**Files:**
- Modify: `settlement/domain/Verdict.java`, `ReconciliationIssue.java`, `settlement/application/IssueRecorder.java`, `AuthorizationRules.java`, `AcquisitionRules.java`, `SourceFileImporter.java`(`conflict`), `ops/application/OpsSettlementService.java`(`toView`), `SettlementIssueView.java`
- Test: `settlement/domain/ReconciliationIssueTest.java`(없으면 신규), `settlement/application/IssueRecorderTest.java`, 그리고 금액 접근자의 타입이 바뀌어 고칠 `SourceFileImporterTest.java`(283~290행 부근의 `.value()` 호출), `AuthorizationReconcileTest.java`(178, 284행 부근)·`AcquisitionReconcileTest.java`(470행 부근)·`IssueRecorderTest.java`(81, 99, 202행 부근)의 `Money.won(...)` 비교, `Money`를 `Verdict.Raise` 생성자에 직접 넘기는 `AuthorizationRulesTest.java`(56행 부근)·`AcquisitionRulesTest.java`(135, 146행 부근)·`IssueRecorderTest.java`(66, 89행 부근)와 `recordConflict`에 넘기는 `IssueRecorderTest.java`(188, 194행 부근)

**Interfaces:**
- Produces:
  - `Verdict.Raise(IssueStatus status, Long expectedAmount, Long actualAmount, String detail, String provider, Long paymentId)`. 생성자는 이것 하나다(`Money` 둘을 받는 생성자를 함께 두면 두 금액에 `null`을 넘기는 기존 호출이 모호해져 컴파일되지 않는다). `Money`를 넘기던 호출부를 위해 `static Raise Verdict.Raise.ofMoney(IssueStatus status, Money expectedAmount, Money actualAmount, String detail, String provider, Long paymentId)`를 두고(null이면 null), `AuthorizationRules`·`AcquisitionRules`의 금액 있는 판정을 이것으로 바꾼다. 두 금액이 `null`인 호출은 그대로 둔다.
  - `ReconciliationIssue`: `expectedAmount`·`actualAmount` 필드와 접근자가 `Long`. `observe`의 `difference`는 둘 다 있고 `Math.subtractExact(actual, expected)`가 성공할 때만 값이 있고, 넘치면 null이다.
  - `IssueRecorder.recordConflict(IssueStage stage, String sourceRef, Long expectedAmount, Long actualAmount, String detail, String provider, LocalDate date, RunContext run)`. `provider`는 null일 수 있다. `SourceFileImporter.conflict`가 `Money`를 넘기던 것을 `.value()`로 고친다.
  - 조회 응답의 `expectedAmount`·`actualAmount`·`difference`는 지금과 같은 JSON 숫자이고 음수가 될 수 있다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void negativeAmountsAreStoredWithSignedDifference() { /* expected −30,000, actual 0 → difference 30,000 */ }
@Test void differenceIsNullWhenSubtractionOverflows() { /* expected Long.MIN_VALUE, actual 1 → 두 금액은 저장, difference null */ }
@Test void existingMoneyCallersProduceSameRowsAsBefore() { /* AMOUNT_MISMATCH 100,000 vs 110,000 → difference 10,000 */ }
@Test void conflictWithoutProviderIsStored() { /* provider null */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*ReconciliationIssueTest' --tests '*IssueRecorderTest'`.
- [ ] **Step 3: 구현** — 위 Interfaces. 기존 테스트는 금액의 수치 기대를 그대로 두고 타입만 바꾼다. 비교는 `Money.won(100_000)` → `100_000L`, `Raise` 생성은 `ofMoney(...)` 또는 `Long` 인자, `recordConflict`는 `Long` 인자다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "이슈 금액을 부호 있는 값으로".

---

### Task 4: 지급 예정·은행 입금 적재와 들어오는 길 (설계 §5.4, §5.9 작업 종류·`/jobs`·`/source-files`, §5.8-4, §5.10, §6 L-1·L-2·L-4·L-6·L-7·O-2)

**Files:**
- Create (`settlement.domain`): `PayoutRecord.java`, `DepositRecord.java`, `PayoutRef.java`
- Create (`settlement.infrastructure`): `PayoutRecordRepository.java`, `DepositRecordRepository.java`
- Modify: `settlement/domain/SourceType.java`, `JobType.java`, `IssueStage.java`, `settlement/application/RejectReason.java`, `ParsedSourceFile.java`, `SourceFileParser.java`, `SourceFileImporter.java`, `SettlementProperties.java`, `SourceArrivalReconciler.java`, `settlement/batch/ImportSourceFileJob.java`, `ops/application/OpsSettlementService.java`(새 종류의 입력 검증), `src/main/resources/application.yml`
- Test: `SourceFileParserTest.java`, `SourceFileImporterTest.java`, `ImportSourceFileJobTest.java`, `SettlementPropertiesTest.java`, `domain/PayoutRefTest.java`, `batch/ReconcileJobTest.java`, `ops/api/OpsSettlementApiTest.java`, `acceptance/SettlementAcceptanceTest.java`, `support/MockGatewayClient.java`, `support/CsvTamper.java`·`CsvTamperTest.java`

**Interfaces:**
- Consumes: Task 1의 `payouts` 파일, Task 2의 다섯 항목 머리행과 V10 테이블, Task 3의 `recordConflict(Long, Long, ...)`.
- Produces:
  - `SourceType`에 `PAYOUTS`, `DEPOSITS`. `JobType`에 `IMPORT_PAYOUTS`, `IMPORT_DEPOSITS`. `IssueStage`에 `DEPOSIT`. `RejectReason`에 `MERCHANT_MISMATCH`, `UNSUPPORTED_CURRENCY`.
  - `SettlementProperties.bankAccountRef`(`settlement.bank-account-ref`, 기본 `BANK-001`, `[A-Za-z0-9_-]{1,32}`가 아니면 기동 실패).
  - `ParsedSourceFile`에 `List<PayoutRow> payouts`, `List<DepositRow> deposits`.
    - `record PayoutRow(int lineNo, String payoutGroupId, String merchantId, LocalDate expectedDate, long netAmount, long feeAmount, String currency, String status)`
    - `record DepositRow(int lineNo, String bankTransactionId, String payoutRef, LocalDate actualDate, long amount)`
  - `SourceFileParser`(생성자에 `SettlementProperties` 추가):
    - `PAYOUTS`: 컬럼 `payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status`. `payoutGroupId` 1\~64자, `merchantId`가 `settlement.merchant-id`와 바이트로 다르면 `MERCHANT_MISMATCH`, `currency`가 `KRW`가 아니면 `UNSUPPORTED_CURRENCY`, `status`는 `SCHEDULED`|`HELD`, `netAmount`는 `0|-?[1-9][0-9]*`이고 `long` 범위, `feeAmount`는 `0|[1-9][0-9]*`, `expectedDate`는 `1582-10-15`\~`9999-12-31`. 나머지 위반은 `MALFORMED_ROW`. 머리행이 `PARTIAL`이면 `HEADER_MISMATCH`. 꼬리행 합계는 `netAmount` 합이고 음수일 수 있다(`0|-?[1-9][0-9]*`). 본문의 합은 정확한 전체 합으로 구해 꼬리행과 비교한다(기존의 행마다 `Math.addExact`는 양수만 있던 두 종류를 위한 것이다). 전체 합이 `long`을 넘으면 `AMOUNT_SUM_MISMATCH`다.
    - `DEPOSITS`: 컬럼 `bankTransactionId,payoutRef,actualDate,amount`. `bankTransactionId` 1\~64자, `payoutRef` 1\~255자(형식은 보지 않는다), `amount`는 양의 정수, `actualDate`가 머리행 날짜와 다르면 `ROW_OUT_OF_BUSINESS_DATE`. 머리행이 `PARTIAL`이면 `HEADER_MISMATCH`.
  - `PayoutRef.of(String provider, String payoutGroupId) -> String`, `PayoutRef.parse(String payoutRef) -> Optional<PayoutRef.Key>`(`record Key(String provider, String payoutGroupId)`). 요소가 정확히 둘이고 둘 다 비어 있지 않고 이스케이프가 올바를 때만 값이 있다. 어떤 입력에도 예외를 던지지 않는다.
  - `PayoutRecord`(접근자 `id, provider, payoutGroupId, merchantId, businessDate, expectedDate, netAmount():long, feeAmount():Money, currency, status, importFileId, lineNo`, `isFrom(importFileId, lineNo)`, `differingFields(...)`: 금액 외 필드 이름 `merchantId, businessDate, expectedDate, feeAmount, currency, status`), `DepositRecord`(접근자 `id, bankAccountRef, bankTransactionId, payoutRef, actualDate, amount():Money, importFileId, lineNo`, `isFrom`, `differingFields`: `payoutRef, actualDate`). 둘 다 갱신 메서드가 없다.
  - `PayoutRecordRepository`: `findByProviderAndPayoutGroupId`(적재기 전용, 파일 상태 무관), `Optional<PayoutRecord> findLoadedByKey(String provider, String payoutGroupId)`, `List<PayoutRecord> findLoadedByImportFileIds(Collection<Long>)`, `List<PayoutRecord> findLoadedByProviderAndBusinessDate(String provider, LocalDate businessDate)`.
  - `DepositRecordRepository`: `findByBankAccountRefAndBankTransactionId`(적재기 전용), `Optional<DepositRecord> findLoadedById(long id)`, `Optional<DepositRecord> findLoadedByKey(String bankAccountRef, String bankTransactionId)`, `List<DepositRecord> findLoadedByImportFileIds(Collection<Long>)`, `List<DepositRecord> findLoadedByPayoutRef(String payoutRef)`.
  - `SourceFileImporter`: 두 행 종류의 `store`. 행 목록을 고르는 `rows(parsed)`(지금은 거래 내역이 아니면 무조건 매입 결과다. `row_count` 저장과 청크 적재가 함께 쓴다)와 `loadChunk`의 행 종류 분기를 네 종류로 바꾼다. 상충은 `stage = DEPOSIT`, `source_ref`는 Global Constraints, 금액은 지급 예정이면 기존·새 `netAmount`, 입금이면 기존·새 `amount`, `provider`는 지급 예정이면 `parsed.source()`, 입금이면 null.
  - `ImportSourceFileJob.run`: `IMPORT_PAYOUTS` → `PAYOUTS`(D−1, D 두 파일). `IMPORT_DEPOSITS`는 `IllegalArgumentException`. `upload`는 네 종류를 받고 작업 종류는 `IMPORT_{type}`다.
  - `SourceArrivalReconciler`: 기대하는 종류는 `TRANSACTIONS`, `ACQUISITIONS`, `PAYOUTS`(입금은 기대하지 않는다). `PAYOUTS`·`DEPOSITS`의 `stage`는 `DEPOSIT`.
  - 운영 API의 입력 검증(`SourceType`·`JobType`에 값이 생기는 순간 열리는 경로를 이 Task에서 닫는다):
    - `POST /jobs`: `IMPORT_PAYOUTS`는 다른 적재 작업과 같은 검증(끝난 영업일, 설정된 결제사). `IMPORT_DEPOSITS`는 400이고 실행 기록을 만들지 않는다.
    - `POST /source-files`: `PAYOUTS`는 기존 두 종류와 같은 검증. `DEPOSITS`는 `source`가 `settlement.bank-account-ref`와 바이트로 같아야 하고(아니면 400, `import_file`·실행 기록 없음), 오늘 영업일을 받으며 미래는 400이다.
  - 테스트 도우미:
    - `MockGatewayClient.Stats`에 `closedThrough`.
    - `CsvTamper.build()`의 꼬리행 합계 컬럼은 컬럼 이름 행에 `netAmount`가 있으면 그것, 없으면 `amount`다. 음수 합계를 그대로 쓴다.
    - `SourceFileImporterTest.load(...)`의 작업 종류를 네 종류에 맞춘다(`IMPORT_{type}`). 입금은 `source`가 계좌 참조다.
    - `SettlementAcceptanceTest.importFiles`와 `ReconcileJobTest.importFiles`가 결제사마다 `IMPORT_TRANSACTIONS` → `IMPORT_PAYOUTS` → `IMPORT_ACQUISITIONS` 순으로 돈다. 이 Task가 끝난 시점에는 입금 단계의 판정이 없으므로(Task 8) 일별 실행을 쓰는 시나리오의 이슈 기대는 그대로다.

- [ ] **Step 1: 실패 테스트**

```java
// SourceFileParserTest
@Test void parsesPayoutsAndDeposits() {}
@Test void rejectsMalformedSignedAmounts() { /* Review Focus 1: -0, +5, 007, 1.0, 1e3, long 범위 밖 → MALFORMED_ROW. Long.MAX_VALUE와 Long.MIN_VALUE는 받는다 */ }
@Test void acceptsNegativeAmountSum() { /* 순액 −30,000 한 행, TRAILER,1,-30000 */ }
@Test void payoutSumIsExactTotalNotRunningSum() { /* 순액 Long.MAX_VALUE, 1, −1과 꼬리행 Long.MAX_VALUE → 정상. Long.MAX_VALUE, 1과 어떤 꼬리행이든 → AMOUNT_SUM_MISMATCH */ }
@Test void payoutFileRejections() { /* L-1: 다른 가맹점 MERCHANT_MISMATCH / USD UNSUPPORTED_CURRENCY / status PAID / PARTIAL / 합계 불일치 / 빈 그룹 ID·65자 / 예정일 0001-01-01 */ }
@Test void depositFileRejections() { /* L-2: actualDate 불일치 ROW_OUT_OF_BUSINESS_DATE / 금액 0·음수 / PARTIAL / payoutRef 256자 */ }
@Test void depositPayoutRefIsNotValidated() { /* "A:", "A:B:C", "A:%ZZ" 모두 통과 */ }
// PayoutRefTest
@Test void roundTripsColonAndPercent() {}
@Test void payoutRefParseRejectsMalformedWithoutThrowing() { /* Review Focus 2 */ }
// SourceFileImporterTest
@Test void loadsPayoutsAndDeposits() { /* 레코드 수와 함께 import_file.row_count·inserted_count가 행 수와 같다(빈 목록으로 LOADED가 되지 않는다) */ }
@Test void duplicateDepositRowInOneFileIsOneRecord() { /* T09-f */ }
@Test void payoutConflictKeepsExistingWithSignedAmounts() { /* L-4: 기존 −30,000, 새 206,850 → SOURCE_CONFLICT stage DEPOSIT, provider = 결제사 */ }
@Test void depositConflictHasNoProviderAndFileStillLoads() { /* L-4: 계좌 참조 32자 설정. provider NULL, 파일 LOADED */ }
@Test void sameBankTransactionOnAnotherDateIsConflict() {}
// ImportSourceFileJobTest
@Test void importPayoutsDownloadsPreviousDayAndRequestedDayAndClosesMock() { /* L-6: import_file 2건, Mock stats.closedThrough = D */ }
@Test void skippedDayIsLoadedByNextRun() { /* L-6 */ }
@Test void importDepositsJobIsNotRunnable() { /* IllegalArgumentException, 실행 기록 0건 */ }
@Test void samePayoutSourceIsExclusive() { /* L-7: 같은 결제사의 IMPORT_PAYOUTS 둘 중 하나는 SettlementJobRunningException. RECONCILE이 RUNNING이면 입금 업로드도 같다 */ }
// SettlementPropertiesTest
@Test void bankAccountRefMustBeShortAndPlain() { /* 33자, 공백, ':' → 기동 실패 */ }
// SourceFileImporterTest (거부)
@Test void rejectedPayoutFileLeavesRejectedRowAndNoRecords() { /* L-1: 정상 행 2개와 다른 가맹점 행 1개 → SourceFileRejectedException(MERCHANT_MISMATCH), import_file REJECTED·completeness NULL, payout_record 0건 */ }
@Test void rejectedDepositFileLeavesRejectedRowAndNoRecords() { /* L-2: 정상 행과 actualDate가 다른 행 → REJECTED, deposit_record 0건 */ }
// CsvTamperTest
@Test void recomputesNegativeNetAmountSumForPayouts() {}
// OpsSettlementApiTest: 기존 expectInvalid(upload("PAYOUTS", ...))의 미지원 종류를 "UNKNOWN"으로 바꾼다
@Test void importPayoutsJobRunsAndImportDepositsJobIs400() { /* O-2 */ }
@Test void depositUploadAcceptsTodayAndRejectsFuture() { /* O-2 */ }
@Test void depositSourceMustMatchAccountRefExactly() { /* Review Focus 5: 대소문자만 다름, 앞뒤 공백 → 400, import_file·settlement_job_run 0건 */ }
@Test void payoutUploadFollowsProviderRules() { /* 미설정 결제사 400, 오늘 영업일 400 */ }
// ReconcileJobTest: importFiles 도우미에 IMPORT_PAYOUTS를 넣는다. 그래서 결제사당 파일 수를 세는 단언(169, 288, 291, 317, 321행 부근)은 4에서 6이 되고,
// 파일을 적재하지 않는 테스트의 SOURCE_FILE_MISSING 건수는 결제사당 3이 된다(추가분의 stage는 DEPOSIT). 전체 이슈 건수를 고정한 단언도 그만큼 는다:
// rerunKeepsRowsAndFirstSeen 5 → 7(두 결제사의 미도착 6 + 내부 1), filesAreMarkedReconciledOnlyOnSuccess 3 → 4(B의 미도착 3 + 내부 1), B의 미도착 참조 집합(170행 부근)에 FILE:PAYOUTS:B:{D}
@Test void missingPayoutFileIsReportedInDepositStage() { /* FILE:PAYOUTS:A:{D} WAITING → 기한 뒤 OPEN → 적재 뒤 RESOLVED */ }
@Test void depositFilesAreNeverExpected() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SourceFileParserTest' --tests '*PayoutRefTest' --tests '*SourceFileImporterTest' --tests '*ImportSourceFileJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `SettlementAcceptanceTest`는 도우미를 고치고, 기대는 두 곳만 바꾼다. (1) `q10b_requestAcceptedAfterFileWasFetchedIsLoadedNextDay`(설계 6장 Q-10'): D가 닫힌 뒤의 접수이므로 `settlementGateway.submit(...)`의 결과가 `Accepted(NEXT_DAY)`, 적재된 `acquisition_record.business_date`가 `NEXT_DAY`, `NOT_ACQUIRED`는 `RESOLVED`, `ACQUISITION_LATE`는 `OPEN` 1건이다. (2) `f1_missingFileAndLostApprovalNeverShowsZeroIssues`와 `t09e_omittedTransactionRowIsExternalMissing`: `importFiles()`를 쓰지 않고 적재를 손으로 실행하는 시나리오다(T09-e에는 결제사마다 `IMPORT_ACQUISITIONS`만 도는 반복문이 있다). 두 시나리오 모두 `IMPORT_ACQUISITIONS` 앞에 두 결제사의 `IMPORT_PAYOUTS`를 넣는다. 넣지 않으면 지급 예정 파일의 `SOURCE_FILE_MISSING`이 결제사마다 하나씩 더 생겨 `assertUnresolved`와 `issueRow("SOURCE_FILE_MISSING")`(유형만으로 한 행을 읽는다)가 깨지고, Task 8에서 T09-e의 `NOT_DEPOSITED`를 만들 지급 예정도 없다. Mock에 직접 청구하는 기존 테스트가 `M001`이 아닌 가맹점 ID를 쓰고 있어 지급 예정 파일이 `MERCHANT_MISMATCH`로 거부되면 그 테스트의 가맹점 ID를 `M001`로 고친다(설계 5.2: 단일 가맹점 전제).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test :mock-gateway:test` 전체 PASS, `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "지급 예정·은행 입금 적재". 본문에 기대나 준비를 고친 4a 테스트(`q10b_...`, `f1_...`, `ReconcileJobTest`의 건수, `OpsSettlementApiTest`의 미지원 종류)를 적는다.

---

### Task 5: 수수료 정책 (설계 §5.5, §6 F-1)

**Files:**
- Create: `settlement/domain/FeePolicy.java`, `settlement/infrastructure/FeePolicyReader.java`
- Test: `settlement/domain/FeePolicyTest.java`, `settlement/infrastructure/FeePolicyReaderTest.java`

**Interfaces:**
- Consumes: Task 2의 `settlement_policy_version`, `settlement_fee_rule`.
- Produces:
  - `record FeePolicy(String version, Map<String, BigDecimal> ratesByProvider)`: `Optional<BigDecimal> rateOf(String provider)`, `static FeePolicy none()`(`version` null, 요율 없음), `static long feeOf(long netPurchase, BigDecimal rate)`(0 이하면 0, 아니면 Global Constraints의 식).
  - `FeePolicyReader.active() -> FeePolicy`: 활성 버전과 그 요율들. 활성 버전이 없으면 `FeePolicy.none()`. 결제사 이름은 바이트로 구분한다.

- [ ] **Step 1: 실패 테스트**

```java
// FeePolicyTest
@Test void pdfExampleFeeIs3150() { /* 210,000 × 0.015 */ }
@Test void feeIsFlooredOnce() { /* F-1: 33,333 × 0.015 = 499.995 → 499 */ }
@Test void nonPositiveNetHasZeroFee() { /* 0, −30,000 */ }
@Test void largeNetDoesNotLosePrecision() { /* Long.MAX_VALUE × 0.999999가 BigDecimal 계산과 같다 */ }
// FeePolicyReaderTest
@Test void readsSeededActiveVersion() { /* version "1", A·B 0.015000 */ }
@Test void missingProviderHasNoRate() { /* F-2의 준비: B 행 삭제 */ }
@Test void noActiveVersionMeansNoRuleForEveryProvider() { /* Review Focus 3 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*FeePolicy*'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 테스트가 정책 행을 바꾸면 끝에 시드로 되돌린다(정리 목록이 이 두 테이블을 지우지 않는다).
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "수수료 정책 테이블 읽기와 합산 후 한 번 절사".

---

### Task 6: 매입 대사의 원승인 비교와 인정 결과 (설계 §5.6)

**Files:**
- Modify: `settlement/domain/IssueType.java`, `settlement/application/AcquisitionFacts.java`, `AcquisitionRules.java`, `settlement/infrastructure/AcquisitionFactsReader.java`
- Test: `settlement/application/AcquisitionRulesTest.java`, `AcquisitionReconcileTest.java`, `domain/IssueTypeTest.java`

**Interfaces:**
- Consumes: Task 2의 `AcquisitionRecord.originalExtTxId()`, `payoutGroupId()`.
- Produces:
  - `IssueType.ACQUISITION_ORIGINAL_MISMATCH(MANUAL)`.
  - `AcquisitionFacts`에 `String originalExtTxId`(청구의 원승인 ID = `CardEntry.authorizationExtTxId()`, `entryDate` 뒤에 둔다). `ResultView`에 `String originalExtTxId`(null 가능), `String payoutGroupId`(null 가능)를 끝에 더한다.
  - `AcquisitionRules.judge`의 비교 순서: 종류가 다르면 `ACQUISITION_KIND_MISMATCH`만 올리고 끝(원승인·금액·지연은 평가하지 않아 결과에 넣지 않는다). 종류가 같고 결과의 `originalExtTxId`가 null이면 원승인은 평가하지 않고 금액·지연을 비교한다. null이 아니고 다르면 `ACQUISITION_ORIGINAL_MISMATCH`를 올리고 금액·지연은 평가하지 않는다. 같으면 `ACQUISITION_ORIGINAL_MISMATCH`를 해소로 넣고 금액·지연을 비교한다.
  - `enum AcquisitionRules.Exclusion { NO_REQUEST, REQUEST_NOT_SENT, REQUEST_SETTLED, PRECEDED_SUBMISSION, NOT_FIRST, KIND_MISMATCH, ORIGINAL_MISMATCH }`.
  - `AcquisitionFactsReader.read(long entryId, LocalDate today) -> AcquisitionFacts`를 더한다(기존 `read(entryId, scope)`는 이것에 위임한다). Task 8의 조회가 대사 밖에서 쓴다.
  - `static Optional<ResultView> AcquisitionRules.recognized(AcquisitionFacts facts)`: 설계 5.6 "인정 결과"의 세 조건. `judge`가 금액·지연 비교에 쓰는 결과를 고르는 코드와 같은 메서드를 쓴다.
  - `static Optional<Exclusion> AcquisitionRules.exclusionOf(AcquisitionFacts facts, long recordId)`: `recordId`는 `facts.results()` 안의 `ACQUIRED` 결과여야 한다. 인정 결과면 빈 값. 아니면 다음 순서로 처음 해당하는 사유: 청구가 `unsent` → `REQUEST_NOT_SENT`, `NETTED`·`REJECTED` → `REQUEST_SETTLED`, 그 결과가 전송보다 먼저 옴 → `PRECEDED_SUBMISSION`, 먼저 적재된 `ACQUIRED`가 아님 → `NOT_FIRST`, 종류 다름 → `KIND_MISMATCH`, 원승인이 다르거나 비어 있음 → `ORIGINAL_MISMATCH`. (`NO_REQUEST`는 대응 청구가 없는 결과에 Task 8이 직접 붙인다.)

- [ ] **Step 1: 실패 테스트**

```java
// AcquisitionRulesTest
@Test void differentOriginalRaisesOriginalMismatchAndSkipsAmountAndLate() { /* 금액도 다르고 매입 영업일도 늦은 결과 → ORIGINAL_MISMATCH만, AMOUNT·LATE는 결과에 없음 */ }
@Test void kindMismatchDoesNotEvaluateOriginal() {}
@Test void sameOriginalClearsOriginalMismatch() {}
@Test void resultWithoutOriginalIsNotCompared() { /* V10 이전 행: ORIGINAL은 결과에 없고 금액·지연은 4a대로 */ }
@Test void existingVerdictsAreUnchangedForMatchingOriginal() { /* 4a 판정표의 대표 행들이 그대로 */ }
@Test void recognizedIsFirstUsableAcquiredWithSameKindAndOriginal() {}
@Test void amountMismatchIsStillRecognized() {}
@Test void firstResultFailingKindOrOriginalMeansNoneRecognized() { /* 둘째 결과가 조건을 만족해도 없음 */ }
@Test void unsentSettledOrPrecededHaveNoRecognizedResult() {}
@Test void exclusionReasonsInOrder() { /* 여섯 사유 각각, 그리고 둘이 겹칠 때 앞의 것 */ }
// AcquisitionReconcileTest
// 기존 lostConflictResponseIsAcceptedUntilNextSubmitThenUnexpected(249행 부근)가 P-7을 이미 재현한다. 이름과 기대를 바꾼다
@Test void lostConflictResponseIsOriginalMismatchThenAlsoUnexpected() { /* P-7. 첫 대사(청구 UNKNOWN): 미해결 이슈는 ACQUISITION_ORIGINAL_MISMATCH OPEN 하나(전에는 0건). 재전송으로 REJECTED가 된 뒤의 대사: UNEXPECTED_ACQUISITION OPEN이 더해지고, ACQUISITION_ORIGINAL_MISMATCH는 OPEN 그대로다(확정된 청구에 결과가 있으면 존재 여부 유형만 평가하므로 건너뛴 유형은 남는다) */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*AcquisitionRulesTest' --tests '*AcquisitionReconcileTest'`.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "매입 대사: 원승인 비교와 인정 결과".

---

### Task 7: 입금 판정 규칙 (설계 §5.7 그룹의 값·그룹 판정·넘침)

**Files:**
- Create: `settlement/application/PayoutGroupKey.java`, `PayoutGroupFacts.java`, `DepositRules.java`
- Modify: `settlement/domain/IssueType.java`
- Test: `settlement/application/DepositRulesTest.java`, `domain/IssueTypeTest.java`

**Interfaces:**
- Consumes: Task 3의 `Verdict.Raise(Long, Long, ...)`, Task 5의 `FeePolicy.feeOf`.
- Produces:
  - `IssueType`에 `PAYOUT_MISSING(AUTO)`, `PAYOUT_UNVERIFIED(AUTO)`, `NOT_DEPOSITED(AUTO)`, `DEPOSIT_SHORT(AUTO)`, `UNMATCHED_DEPOSIT(AUTO)`, `PAYOUT_GROSS_MISMATCH(MANUAL)`, `FEE_MISMATCH(MANUAL)`, `NEGATIVE_PAYOUT(MANUAL)`, `PAYOUT_HELD(MANUAL)`, `DEPOSIT_OVER(MANUAL)`.
  - `record PayoutGroupKey(String provider, String payoutGroupId)`.
  - `record PayoutGroupFacts(PayoutGroupKey key, PayoutView payout, LocalDate earliestAcquisitionDate, boolean payoutFilesLoaded, boolean finalLoaded, Long ourNet, String policyVersion, BigDecimal feeRate, Long depositSum, LocalDate today, int pendingDueDays)`.
    - `record PayoutView(long recordId, String status, long netAmount, long feeAmount, LocalDate expectedDate)`. 지급 예정이 없으면 `payout`이 null이다.
    - `payoutFilesLoaded`: 그 결제사의 매입 영업일들 모두에 지급 예정 파일이 `LOADED`. `finalLoaded`: 매입 영업일들 모두에 `FINAL` 매입 결과 파일이 `LOADED`.
    - `ourNet`·`depositSum`이 null이면 합산이 넘친 것이다. `feeRate`가 null이면 요율이 없는 것이다.
  - `record DepositRules.GroupAmounts(Long ourNet, Long ourFee, Long payoutGross, Long expectedDeposit, Long depositSum)`와 `static GroupAmounts DepositRules.amounts(PayoutGroupFacts facts)`. `judgeGroup`과 조회 API가 같은 값을 쓴다. `ourFee`는 `ourNet`과 `feeRate`가 둘 다 있을 때만, `payoutGross`는 지급 예정이 있고 `net + fee`가 넘치지 않을 때만, `expectedDeposit`은 지급 예정이 있을 때만(`SCHEDULED`이고 순액 > 0이면 순액, 아니면 0) 값이 있다.
  - `static Map<IssueType, Verdict> DepositRules.judgeGroup(PayoutGroupFacts facts)`: 설계 5.7의 표. 평가하지 않은 유형은 결과에 넣지 않는다.
    - 지급 예정 없음 → 결과는 `PAYOUT_MISSING` 하나뿐(`payoutFilesLoaded`가 거짓이고 기한 내면 `WAITING`, 아니면 `OPEN`).
    - 지급 예정 있음 → `PAYOUT_MISSING` 해소(`resolutionRef = SourceRef.of("PAYOUT_ID", recordId)`), `PAYOUT_UNVERIFIED`·`NEGATIVE_PAYOUT`·`PAYOUT_HELD`·`NOT_DEPOSITED`·`DEPOSIT_SHORT`·`DEPOSIT_OVER`는 항상 들어간다.
    - `finalLoaded`가 거짓 → `PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`는 결과에 없다. 참 → `PAYOUT_GROSS_MISMATCH`는 들어가고, N = G일 때만 `FEE_MISMATCH`가 들어간다.
    - 금액 칸: 설계 5.7 표의 "예상 / 실제" 열. `NEGATIVE_PAYOUT`·`PAYOUT_HELD`는 예상 없음, 실제 `netAmount`.
    - `detail`: `FEE_MISMATCH`는 `policyVersion={v};feeRate={rate.toPlainString()}`, 요율이 없으면 `NO_FEE_RULE`(예상 금액 없음, 실제는 `feeAmount`). 넘침은 `AMOUNT_OVERFLOW`.
    - 넘침: `ourNet`이 null이거나 `payoutGross`를 구할 수 없으면 `PAYOUT_GROSS_MISMATCH` `OPEN`(구하지 못한 쪽 금액 null), `FEE_MISMATCH`는 넣지 않는다. `depositSum`이 null이면 `DEPOSIT_OVER` `OPEN`(실제 null), `NOT_DEPOSITED`·`DEPOSIT_SHORT`는 해소.
    - 모든 `Raise`의 `provider`는 `key.provider()`, `paymentId`는 null.

- [ ] **Step 1: 실패 테스트** — 기준 사실: N 210,000, 요율 `new BigDecimal("0.015000")`(DB의 `DECIMAL(7,6)`과 같은 scale 6), 지급 예정 `SCHEDULED` 순액 206,850·수수료 3,150·예정일 D+2, 최종본 적재, 입금 0, 오늘 D+1.

```java
@Test void pdfExampleBeforeDepositIsOnlyNotDepositedWaiting() { /* S-2: NOT_DEPOSITED WAITING(예상 206,850, 실제 0), 나머지 유형은 모두 해소 */ }
@Test void notDepositedOpensAfterExpectedDate() { /* T09-a: 오늘 D+2 WAITING, D+3 OPEN */ }
@Test void shortDepositWaitsUntilExpectedDateThenOpensWithMinus100() { /* T09-b: 입금 206,750. D+2 DEPOSIT_SHORT WAITING·NOT_DEPOSITED 해소. D+3 OPEN 예상 206,850 실제 206,750 */ }
@Test void fullDepositClearsAllDepositTypes() { /* T09-b' */ }
@Test void overDepositIsOpenRegardlessOfDate() { /* D-5 */ }
@Test void missingPayoutWaitsThenOpens() { /* P-9: 결과는 PAYOUT_MISSING 하나뿐. payoutFilesLoaded 참이면 기한 전에도 OPEN */ }
@Test void unverifiedSkipsGrossAndFeeButEvaluatesDeposit() { /* P-10: finalLoaded 거짓 → PAYOUT_UNVERIFIED WAITING, GROSS·FEE는 결과에 없음, NOT_DEPOSITED는 있음. 기한 뒤 OPEN(P-11) */ }
@Test void grossMismatchSkipsFee() { /* P-2: 순액 196,850 → GROSS 예상 210,000 실제 200,000, FEE는 결과에 없음 */ }
@Test void feeMismatchWhenGrossEqual() { /* P-1: 수수료 3,250·순액 206,750 → FEE 예상 3,150 실제 3,250, detail policyVersion=1;feeRate=0.015000 */ }
@Test void missingFeeRuleIsFeeMismatchWithoutExpected() { /* F-2: detail NO_FEE_RULE */ }
@Test void heldPayoutExpectsNoDeposit() { /* D-1: PAYOUT_HELD OPEN, NOT_DEPOSITED 해소. 입금이 있으면 DEPOSIT_OVER */ }
@Test void negativePayoutExpectsNoDeposit() { /* D-4: N −30,000, 순액 −30,000·수수료 0 → NEGATIVE_PAYOUT OPEN(실제 −30,000), GROSS·FEE·NOT_DEPOSITED 해소 */ }
@Test void zeroNetGroupHasNoIssues() { /* D-7 */ }
@Test void everyWaitingCapableTypeIsAlwaysPresentWhenPayoutExists() { /* 보류·음수·미검증 조합 모두에서 네 유형이 결과에 있다 */ }
@Test void overflowedOurNetIsGrossMismatchWithoutExpected() { /* 넘침 1 */ }
@Test void overflowedPayoutGrossIsGrossMismatchWithoutActual() { /* 순액 Long.MAX_VALUE, 수수료 1 */ }
@Test void overflowedDepositSumIsDepositOverWithoutActual() { /* 넘침 2 */ }
@Test void amountsExposeTheFiveValues() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*DepositRulesTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "입금 판정 규칙: 지급 대상액·수수료·입금액 세 층".

---

### Task 8: 입금 대사와 평가 대상 (설계 §5.7 단위·입금 한 건, §5.8, §6 P-8·P-9·P-12·D-2·D-5·D-6)

**Files:**
- Create: `settlement/application/DepositReconciler.java`, `PayoutGroupDetail.java`, `settlement/infrastructure/PayoutGroupFactsReader.java`
- Modify: `settlement/application/ReconcileTargets.java`, `SourceArrivalReconciler.java`(`@Order(4)`), `InternalCheckReconciler.java`(`@Order(5)`), `StageReconciler.java`(주석), `settlement/infrastructure/ReconcileTargetReader.java`, `AcquisitionRecordRepository.java`, `ImportFileRepository.java`, `settlement/batch/ReconcileJob.java`
- Test: `settlement/application/DepositReconcileTest.java`, `ReconcileTargetsTest.java`, `batch/ReconcileJobTest.java`

**Interfaces:**
- Consumes: Task 4의 두 저장소와 `PayoutRef`, Task 5의 `FeePolicyReader.active()`, Task 6의 `AcquisitionRules.recognized`·`exclusionOf`와 `AcquisitionFactsReader.read`, Task 7의 `PayoutGroupFacts`·`DepositRules`.
- Produces:
  - `ReconcileTargets(Set<AuthKey> authKeys, Set<Long> entryIds, Set<Long> orphanAcquisitionRecordIds, Set<PayoutGroupKey> payoutGroups, Set<Long> depositIds, List<Long> importFileIds)`.
  - `ReconcileTargetReader.collect`가 더하는 것(설계 5.8):
    - 아직 반영 안 한 파일의 지급 예정 행 → 그 그룹. 매입 결과 행 중 `payoutGroupId`가 있는 것 → 그 그룹(대응 청구 유무와 무관). 입금 행 → `depositIds`와, `PayoutRef.parse`가 성공하면 그 그룹.
    - 열린 이슈의 `PAYOUT:` → 그 그룹. `DEPOSIT:` → `findLoadedByKey`로 찾은 입금의 ID와 그 그룹.
    - 맨 끝에, 모인 `entryIds` 전부에 대해 그 원장의 청구와 결제사·요청 ID가 같은 적재된 `ACQUIRED` 결과의 그룹을 더한다(4a가 승인 키를 더하는 자리와 같다).
  - `AcquisitionRecordRepository.findLoadedAcquiredByProviderAndPayoutGroupId(String provider, String payoutGroupId) -> List<AcquisitionRecord>`(적재 순), `ImportFileRepository.existsLoaded(SourceType type, String source, LocalDate businessDate, Completeness completeness) -> boolean`.
  - `record PayoutGroupDetail(PayoutGroupFacts facts, PayoutRecord payout, Set<LocalDate> acquisitionDates, List<Member> members, List<DepositRecord> deposits)`.
    - `record Member(long recordId, String externalAcquisitionId, String requestId, String kind, long resultAmount, Long entryId, Long paymentId, Long requestAmount, boolean counted, AcquisitionRules.Exclusion exclusion)`.
  - `PayoutGroupFactsReader.detail(PayoutGroupKey key, LocalDate today, FeePolicy policy) -> Optional<PayoutGroupDetail>`(읽기 전용, 쓰지 않는다)와, `FeePolicyReader.active()`를 읽어 위임하는 `detail(PayoutGroupKey key, LocalDate today)`(조회 API용). 대사는 정책을 한 번 읽어 세 인자 메서드에 넘긴다: 지급 예정도 없고 그 그룹을 가리키는 `ACQUIRED` 결과도 없으면 빈 값. 구성 거래는 그 그룹을 가리키는 `ACQUIRED` 결과마다 하나. 대응 청구(결제사·요청 ID 일치)가 없으면 `NO_REQUEST`, 있으면 그 청구의 원장으로 `AcquisitionFactsReader.read`를 읽어 `exclusionOf`로 정한다. `ourNet`은 `counted`인 구성 거래의 **청구 금액**을 `PURCHASE`는 더하고 `REFUND`는 뺀 정확한 전체 합이다(최종 합이 `long`을 넘을 때만 null. 거래 순서에 따라 달라지지 않는다). `depositSum`은 `findLoadedByPayoutRef(PayoutRef.of(provider, groupId))`의 합(넘치면 null).
  - `DepositReconciler`(`@Order(3)`): `targets.payoutGroups()`마다 `detail`을 읽어 있으면 `recorder.apply(IssueStage.DEPOSIT, SourceRef.of("PAYOUT", provider, payoutGroupId), DepositRules.judgeGroup(facts), scope.businessDate(), scope.run())`. `targets.depositIds()`마다 입금을 읽어 `payoutRef`와 일치하는 적재된 지급 예정이 있으면 `UNMATCHED_DEPOSIT` 해소(`resolutionRef = SourceRef.of("PAYOUT_ID", id)`), 없으면 `OPEN`(실제 = 금액, `provider` null). 수수료 정책은 `reconcile` 한 번에 `FeePolicyReader.active()`를 한 번 읽는다.
  - `ReconcileJob`의 요약에 `payoutGroups`, `deposits`를 더한다.
  - 재조정기 순서: 승인 1, 매입 2, 입금 3, 원천 도착 4, 내부 점검 5.

- [ ] **Step 1: 실패 테스트**

```java
// ReconcileTargetsTest
@Test void newPayoutAcquisitionAndDepositRowsPointToTheirGroups() {}
@Test void orphanAcquiredResultStillCollectsItsGroup() {}
@Test void openPayoutAndDepositIssuesAreReevaluated() {}
@Test void changedRequestCollectsGroupsOfAllItsAcquiredResults() { /* 인정 결과가 아닌 둘째 결과의 그룹도 */ }
// DepositReconcileTest (실제 DB, 파일은 테스트가 만들어 적재)
@Test void groupKnownOnlyFromAcquisitionsIsPayoutMissing() { /* P-9: WAITING → 기한 뒤 OPEN → 지급 예정 적재 뒤 RESOLVED. 그룹 행이 빠진 지급 예정 파일이면 바로 OPEN */ }
@Test void emptyFinalFileReevaluatesGroupThroughOpenWaitingIssue() { /* P-12: 지급 예정·전액 입금 → PAYOUT_UNVERIFIED WAITING. 빈 FINAL 적재 뒤 RESOLVED, PAYOUT_GROSS_MISMATCH OPEN(예상 0) */ }
@Test void requestStatusChangeReevaluatesGroupWithoutNewSource() { /* P-8, 실제 Mock으로: 테스트가 같은 requestId·같은 원승인·businessDate만 D−1인 청구를 Mock에 먼저 접수시킨다 → 앱의 청구는 409 응답을 잃어 UNKNOWN(AcquisitionReconcileTest의 응답 유실 준비와 같은 방식) → 지급 예정·매입 결과와 전액 입금 적재·대사: 그 결과가 인정되어 그룹의 N = 금액, 그 그룹의 미해결 이슈 0건(열린 이슈가 남으면 그것 때문에 그룹이 다시 평가되어 청구 변화에 따른 수집을 검증하지 못한다) → 다음 영업일에 재전송으로 REJECTED 확정 → 새 파일 없이 대사: N = 0, PAYOUT_GROSS_MISMATCH OPEN, 매입 단계는 UNEXPECTED_ACQUISITION OPEN */ }
@Test void foreignOriginalResultIsExcludedFromOurNet() { /* P-7의 그룹 쪽: 다른 원승인의 결과는 N에 들어가지 않아 PAYOUT_GROSS_MISMATCH OPEN, 조회한 구성 거래의 사유는 ORIGINAL_MISMATCH */ }
@Test void laterFinalWithExtraRowReevaluatesItsGroup() { /* L-5: 정상 판정 뒤 행이 하나 더 든 FINAL 적재·대사 → 그 그룹의 N이 늘어 PAYOUT_GROSS_MISMATCH OPEN(지급 예정은 그대로다) */ }
@Test void rowMissingFromFinalStillCountsInOurNet() { /* L-5: PARTIAL의 행이 FINAL에서 빠져도 N에 계속 들어가 지급 예정과 같으면 이슈 없음 */ }
@Test void duplicateAndAmountTamperedResultsDoNotMoveOurNet() { /* P-4, P-5 첫째: GROSS 없음 */ }
@Test void kindOrOriginalTamperedResultLeavesOurNet() { /* P-5 둘째·셋째: GROSS OPEN */ }
@Test void unrequestedAcquisitionInGroupIsGrossMismatch() { /* P-6 */ }
@Test void unmatchedDepositResolvesWhenPayoutArrives() { /* D-6: UNMATCHED_DEPOSIT OPEN(provider NULL) → RESOLVED, 그 입금이 합계에 들어가 NOT_DEPOSITED 없음 */ }
@Test void malformedPayoutRefIsUnmatchedNotFailure() { /* Review Focus 2, D-2 */ }
@Test void extraDepositAfterCleanReconcileIsDepositOver() { /* D-5 */ }
@Test void splitDepositsResolveShortage() { /* D-3 */ }
@Test void ourNetIsExactTotalRegardlessOfMemberOrder() { /* 인정된 PURCHASE(Long.MAX_VALUE), PURCHASE(1), REFUND(1)과 지급 대상액 Long.MAX_VALUE → PAYOUT_GROSS_MISMATCH 없음 */ }
@Test void missingFeeRuleRaisesFeeMismatch() { /* F-2: B의 요율 행 삭제 */ }
@Test void noActivePolicyRaisesFeeMismatchNotFailure() { /* Review Focus 3 */ }
@Test void laterDateResultPointingToSameGroupReopensUnverified() { /* 설계 5.7: D+1의 PARTIAL 행이 같은 그룹을 가리킴 → PAYOUT_UNVERIFIED 다시 열림, 열린 GROSS는 그대로 */ }
@Test void repeatedReconcileKeepsRowsAndFirstSeen() { /* R-1을 입금 단계에 */ }
@Test void lostRunWritesNothing() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*DepositReconcileTest' --tests '*ReconcileTargetsTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 기존 테스트에서 함께 고칠 것(승인·매입·내부 단계의 기대는 바꾸지 않는다):
  - `ReconcileJobTest`의 실행 요약 Map 전체 일치 단언(126행 부근)에 `payoutGroups`, `deposits` 키를 더한다(그 테스트의 값으로). 전체 이슈가 0건이라고 단언하는 곳(145~151, 237, 382행 부근)은 그 테스트의 매입 결과가 지급 그룹을 가리키면 입금 단계 이슈를 기대에 더한다.
  - 그 밖에 전체 이슈 집합을 단언하는 테스트도 같다. 매입 결과만 적재하고 지급 예정을 적재하지 않는 테스트는 그룹마다 `PAYOUT_MISSING`이 생긴다. `AcquisitionReconcileTest`는 `ENTRY:`·`ACQREC:` 참조의 이슈만 골라 단언하므로 바꿀 것이 없다.
  - 수수료 정책 행을 바꾸는 테스트(`missingFeeRuleRaisesFeeMismatch`, `noActivePolicyRaisesFeeMismatchNotFailure`)는 실패해도 시드(버전 `'1'` 활성, `A`·`B` `0.015000`)가 복원되게 `@AfterEach`에서 되돌린다. 정리 목록이 두 정책 테이블을 지우지 않고 대사는 별도 트랜잭션으로 돌기 때문에, 남으면 뒤의 테스트에서 정상 그룹에 `FEE_MISMATCH`가 생긴다. Task 5와 Task 10의 정책 변경 테스트도 같은 방식으로 되돌린다.
  - `SettlementAcceptanceTest`: `unresolved()`를 `stage`가 `DEPOSIT`이 아닌 이슈로 좁히고(기존 `assertUnresolved`·`assertNoUnresolvedIssues` 호출은 그대로 4a 단계의 기대다), `assertUnresolvedDeposit(Tuple...)`을 더한다. 입금 단계를 통째로 빼면 뜻밖의 지급 대상액·수수료 불일치가 숨으므로, 기존 시나리오 아홉 개 모두에서 4a 단계를 단언하는 지점마다 입금 단계의 기대도 단언한다. 설계 5.7로 계산한 기대는 다음과 같다. 다르게 나오면 먼저 구현 결함인지 확인하고, 시나리오의 시각 때문이면 근거를 커밋 본문에 적는다.

    | 시나리오 | 입금 단계의 미해결 이슈 |
    |---|---|
    | `s1_...`, `t09d_...`, `t09e_...` | `NOT_DEPOSITED` `WAITING` 1건 |
    | `t09c_...` | D+1 대사 뒤와 D+2 대사 뒤 모두 `NOT_DEPOSITED` `WAITING` 1건(100,000원 그룹, D+2가 예정일) |
    | `q1_...` | D+1 대사 뒤 `NOT_DEPOSITED` `WAITING` 1건. D+2 대사 뒤 `NOT_DEPOSITED` `WAITING`(D의 그룹)과 `NEGATIVE_PAYOUT` `OPEN`(환불만 있는 D+1의 그룹) |
    | `q10_...`, `q10b_...` | D+1 대사 뒤 0건(앱에 매입 결과가 없다). D+2 대사 뒤 `NOT_DEPOSITED` `WAITING` 1건(D+1의 그룹) |
    | `f1_...` | 0건(매입이 없고 지급 예정 파일은 Task 4에서 적재하게 했다) |
    | `q7_...` | `NOT_DEPOSITED` `WAITING` 1건(복합결제의 카드 80,000원 그룹). 보상 취소 건은 승인·취소 청구가 둘 다 `NETTED`라 지급 그룹에 들어가지 않는다 |
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS, `LedgerSnapshot.assertUnchangedSince`.
- [ ] **Step 5: 커밋** — "입금 대사와 지급 그룹·입금 단위의 평가 대상". 본문에 기대를 고친 4a 테스트 이름을 적는다.

---

### Task 9: 지급 그룹 조회 API와 입금 단계 조회 (설계 §5.9, §6 G-1·G-2, L-7의 응답 코드)

**Files:**
- Create: `ops/application/PayoutGroupView.java`, `PayoutGroupSummaryView.java`
- Modify: `ops/api/OpsSettlementController.java`, `OpsProblems.java`, `ops/application/OpsSettlementService.java`, `OpsErrorCode.java`
- Test: `ops/api/OpsSettlementApiTest.java`

**Interfaces:**
- Consumes: Task 4의 운영 API 입력 검증과 `PayoutRecordRepository.findLoadedByProviderAndBusinessDate`, Task 7의 `DepositRules.amounts`, Task 8의 `PayoutGroupFactsReader.detail(key, today)`.
- Produces:
  - `OpsErrorCode.PAYOUT_GROUP_NOT_FOUND`. `OpsProblems`의 두 switch(`statusOf`, `detailOf`)는 `default`가 없으므로 함께 고친다: 404, "지급 그룹을 찾을 수 없습니다".
  - `GET /issues`: `stage=DEPOSIT`(enum에 추가된 값이 그대로 걸러진다. 테스트로 고정).
  - `GET /payout-groups?provider=&businessDate=` → 200 `{"items":[PayoutGroupSummaryView]}`. 그 결제사·매입 영업일의 그룹(지급 예정 레코드와, 그 영업일의 `ACQUIRED` 결과가 가리키는 그룹의 합집합, ID 순). `record PayoutGroupSummaryView(String payoutGroupId, boolean payoutLoaded, Long netAmount, LocalDate expectedDate, long unresolvedIssues)`. `provider`가 설정에 없거나 날짜 형식이 틀리면 400.
  - `GET /payout-groups/detail?provider=&payoutGroupId=` → 200 `PayoutGroupView` / 404 `PAYOUT_GROUP_NOT_FOUND` / 400(`provider`가 설정에 없음, `payoutGroupId`가 비었거나 64자 초과).
    - `PayoutGroupView`: `provider`, `payoutGroupId`, `payout`(`status`, `netAmount`, `feeAmount`, `expectedDate`, `merchantId`, `currency`. 없으면 null), `acquisitionDates`, `finalLoaded`, `ourNet`, `policyVersion`, `feeRate`, `ourFee`, `payoutGross`, `expectedDeposit`, `depositSum`, `issues`(그 그룹 `source_ref`의 이슈: `issueType`, `status`, `expectedAmount`, `actualAmount`, `difference`, `lastSeenAt`), `members`(Task 8의 `Member` 필드 그대로, `exclusion`은 이름 또는 null), `deposits`(`bankTransactionId`, `actualDate`, `amount`).
    - "오늘"은 `calendar.today(clock)`. 조회는 읽기 전용 트랜잭션이고 아무것도 쓰지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void concurrentImportPayoutsIs409() { /* L-7: 같은 결제사의 IMPORT_PAYOUTS가 RUNNING인 동안 두 번째 요청 → 409 SETTLEMENT_JOB_RUNNING(기존 409 테스트의 준비 방식) */ }
@Test void depositUploadDuringReconcileIs409() { /* L-7 */ }
@Test void issuesCanBeFilteredByDepositStage() {}
@Test void groupDetailShowsBasisAndMembers() { /* G-1: N 210,000, F 3,150, G 210,000, E 206,850, S 0, members 2건 counted, 상쇄된 30,000원 쌍은 없음 */ }
@Test void groupDetailMarksUnrequestedAcquisition() { /* G-2: exclusion NO_REQUEST, counted false */ }
@Test void unknownGroupIs404() { /* G-2: 응답의 code가 PAYOUT_GROUP_NOT_FOUND */ }
@Test void groupLookupRejectsBadParametersAndAcceptsOddIds() { /* Review Focus 4: 미설정 결제사·빈 ID·65자 → 400. '/'·'%'·공백이 든 ID의 그룹은 200 */ }
@Test void groupListUnionsPayoutsAndAcquisitionOnlyGroups() { /* 지급 예정이 없는 그룹은 payoutLoaded false, netAmount null */ }
@Test void groupLookupWritesNothing() { /* 조회 전후 reconciliation_issue·settlement_job_run 행이 같다 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*OpsSettlementApiTest'`.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "정산 운영 API: 지급 그룹 조회".

---

### Task 10: 인수 테스트와 문서 (설계 §6, §8)

**Files:**
- Modify: `src/test/java/com/paymentlab/acceptance/SettlementAcceptanceTest.java`, `docs/spec/decisions.md`, `README.md`
- Create: `src/test/java/com/paymentlab/support/DepositFile.java`(입금 파일을 만드는 테스트 도우미)

**Interfaces:**
- Consumes: 앞의 모든 Task.
- Produces:
  - `DepositFile.of(String bankAccountRef, LocalDate actualDate).row(String bankTransactionId, String payoutRef, long amount).build() -> byte[]`(다섯 항목 머리행 `FINAL`, 꼬리행 포함).
  - 인수 테스트 도우미: `uploadDeposit(LocalDate date, String bankTransactionId, String payoutRef, long amount)`, `payoutGroupId(String provider, LocalDate businessDate)`(적재된 `payout_record`에서). `assertUnresolvedDeposit(Tuple...)`은 Task 8이 만들었다.

- [ ] **Step 1: 인수 테스트 추가** — 모든 시나리오는 끝에 `assertLedgersIntact`를 부른다.

```java
@Test void s2_pdfExamplePayoutIs206850WithFee3150() { /* S-2: 일별 실행 뒤 payout_record 1건(fee 3,150, net 206,850, expected D+2), 그 영업일 매입 결과 파일 FINAL, 미해결 이슈는 NOT_DEPOSITED WAITING 1건뿐(전 단계 통틀어) */ }
@Test void t09a_noDepositWaitsUntilExpectedDateThenOpens() { /* D+2 WAITING, D+3 OPEN, 같은 행·first_seen_at 유지 */ }
@Test void t09b_depositShortBy100WaitsThenOpens() { /* D+2 입금 206,750 → NOT_DEPOSITED RESOLVED, DEPOSIT_SHORT WAITING. D+3 OPEN, expected 206,850, actual 206,750, difference −100. GROSS·FEE 이슈 행 없음 */ }
@Test void t09b2_fullDepositLeavesNoUnresolvedIssue() { /* T09-b' */ }
@Test void t09f_duplicatedDepositRowCountsOnce() {}
@Test void p1_feeTamperedPayoutIsFeeMismatchOnly() { /* P-1: Mock의 지급 예정 파일을 받아 수수료 3,150 → 3,250, 순액 206,850 → 206,750으로 고쳐 업로드(IMPORT_PAYOUTS 대신). FEE_MISMATCH 예상 3,150 실제 3,250 차이 +100, detail에 policyVersion=1. PAYOUT_GROSS_MISMATCH 없음. NOT_DEPOSITED의 예상은 206,750 */ }
@Test void p2_netTamperedPayoutIsGrossMismatchOnly() { /* P-2: 순액 196,850(수수료 3,150 그대로) → PAYOUT_GROSS_MISMATCH 예상 210,000 실제 200,000 차이 −10,000, FEE_MISMATCH 없음 */ }
@Test void p3_droppedAcquisitionGroupIsConsistent() { /* fee 1,500, net 98,500, GROSS 없음, NOT_ACQUIRED는 4a대로 */ }
@Test void p10_acquisitionsBeforePayoutsWaitsThenResolvesOnFinal() { /* ④ → ① → ③ → 대사 → ④ → 대사 */ }
@Test void p10b_nextDailyRunFetchesFinalOfPreviousDay() { /* P-10' */ }
@Test void p13_payoutDownloadFailingTwoDaysIsRecoveredByRerun() { /* settlementGateway 스파이로 A의 payouts 내려받기만 Unavailable. D+3 복구 전 SOURCE_FILE_MISSING(PAYOUTS, D)·PAYOUT_MISSING OPEN. IMPORT_PAYOUTS(D)·IMPORT_ACQUISITIONS(D) 재실행·대사 뒤 둘 다 RESOLVED, D의 매입 결과 최종본이 LOADED, PAYOUT_UNVERIFIED·PAYOUT_GROSS_MISMATCH·FEE_MISMATCH 없음 */ }
@Test void p14_lateAcceptanceDuringPayoutOutageLandsInFetchedRange() { /* Mock 매입 영업일 D+2, ACQUISITION_LATE OPEN */ }
@Test void d1_heldPayoutThenDepositIsOver() {}
@Test void d4_refundOnlyDayIsNegativePayout() { /* 4a Q-1의 흐름. NEGATIVE_PAYOUT OPEN, NOT_DEPOSITED 없음 */ }
@Test void d7_purchaseAndRefundInSameGroupNetZero() { /* PURCHASE에 DELAY 1 */ }
@Test void f2_missingFeeRuleIsReported() { /* 끝에 시드 복원 */ }
```

- [ ] **Step 2: 실패 확인 뒤 통과** — `./gradlew --offline :test --tests '*SettlementAcceptanceTest'`. 실패하는 시나리오가 구현 결함이면 해당 Task의 코드를 고치고 그 Task의 단위·통합 테스트를 더한다. 설계와 어긋나면 멈추고 보고한다.
- [ ] **Step 3: 전 단계 확인** — 새 시나리오는 `assertUnresolved(...)`(승인·매입·내부 단계)와 `assertUnresolvedDeposit(...)`을 둘 다 불러 전 단계의 미해결 이슈 집합을 고정한다. 기존 시나리오의 입금 단계 단언은 Task 8이 넣었다.
- [ ] **Step 4: 결정 기록** — `docs/spec/decisions.md`에 "Phase 4b 지급·입금 대사 결정" 절을 설계 8장의 항목대로 쓴다. 4a 절의 "알려진 한계" 두 건("자정에 걸친 매입 접수", "원승인 ID가 없어…")을 4b에서 해소했다고 고친다. "HTTP 응답 코드" 표에 404 `PAYOUT_GROUP_NOT_FOUND`. 구현하며 설계에 없던 것을 정했으면 "설계서에 없던 것을 구현하며 정한 것"으로, 기대를 고친 4a 테스트는 목록으로 적는다(각 Task 커밋 본문에서 모은다). 설계 9장의 이월과 Codex 리뷰 결과(3회 FAIL, 기각 1건)도 적는다.
- [ ] **Step 5: README** — "정산 대사" 절을 4b에 맞춘다: 일별 실행 순서 ①~⑤와 ③의 순서 경고, V10 전환 조건, 지급 예정 내려받기가 여러 날 실패했을 때의 복구, 네 파일의 형식(머리행 다섯 항목), 입금 파일 업로드 예시, 입금 단계 이슈 유형 표와 대응 절차, 지급 그룹 조회 예시, Mock과 앱의 요율이 같아야 한다는 전제, 새 설정 세 개. 머리말의 구현 범위 문장과 문서 링크를 고친다.
- [ ] **Step 6: 전체 확인** — `./gradlew --offline :test :mock-gateway:test` 전체 PASS.
- [ ] **Step 7: 커밋** — "Phase 4b 인수 테스트(T09 입금 부분)와 결정 기록·README".
