# Phase 4c 영업일 마감·스냅샷 해시·조정 이력·정책 적용 시작일·이슈 수동 종결 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 검증이 끝난 지급 그룹을 영업일의 회차로 확정해 스냅샷과 해시를 남기고(중단 후 재실행해도 같은 해시, T10), 그 뒤의 변화는 조정과 수동 종결로만 기록해 확정한 회차가 바뀌지 않게 한다(T11).

**Architecture:** 4a의 실행기(`SettlementJobRunner`)·실행 소유 확인(`RunGuard`)·훅(`SettlementHooks`) 위에 작업 `CLOSE_SETTLEMENT`를 더한다. 마감은 준비 트랜잭션(회차와 대상 고정) → 대상 단위 청크(항목·행 삽입) → 종료 트랜잭션(해시와 `CLOSED`)이고, 준비 단계의 결정은 `settlement_run_target`에, 확정 내용은 삽입만 하는 `settlement_item`·`settlement_item_line`에 둔다. 포함·제외와 해시는 DB 없이 검증하는 순수 코드(`CloseRules`, `SnapshotHash`)이고, 금액은 4b의 지급 그룹 계산(`PayoutGroupFactsReader`)을 고정한 정책으로 다시 부른다. 운영 명령(정책 등록, 조정, 수동 종결, 포기)과 준비 트랜잭션은 모두 기존 작업 시작 잠금을 먼저 잡아 서로와 작업 시작에 대해 직렬화된다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Spring Data JPA(Hibernate 7, `ddl-auto: validate`), `JdbcTemplate`, Testcontainers, JUnit 5, AssertJ, Mockito 스파이, MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-25-phase4c-settlement-close-design.md`(이하 "설계", 커밋 `7f628b3`). 앞 단계는 4a 설계(`2026-12-23-phase4a-reconciliation-design.md`)와 4b 설계(`2026-12-25-phase4b-payout-deposit-design.md`)다. 각 Task는 표시한 절을 함께 읽는다. 이 설계서는 Codex 리뷰 3회에서 PASS를 받지 못했다(3회차 지적 2건은 고쳤으나 재검증하지 않았다). 구현 중 설계와 코드가 어긋나거나 설계가 판정을 정하지 않은 경우를 만나면 추측하지 말고 Task를 멈추고 보고한다.

## Global Constraints

- 4a 계획(`docs/superpowers/plans/2026-12-24-phase4a-reconciliation.md`)과 4b 계획(`2026-12-25-phase4b-payout-deposit.md`)의 Global Constraints를 그대로 따른다(한국어 주석·커밋, 패키지 의존(`SettlementDependencyTest`), settlement는 결제·포인트 테이블에 쓰지 않음, UTC `DATETIME(6)`, 고정 sleep 금지, `./gradlew --offline`, 훅 빈 방식, 정확한 전체 합, 로그 금지 항목). 아래는 4c가 바꾸거나 더하는 것이다.
- Mock은 바꾸지 않는다. 4c에는 외부 호출이 없다.
- **미해결**은 `WAITING`·`OPEN`이다. `RESOLVED`와 `CLOSED`는 미해결이 아니다. "`RESOLVED`가 아님"으로 미해결을 가리는 코드를 남기지 않는다.
- **잠금 순서**: `settlement_job_lock` → `settlement_job_run` → 그 밖의 settlement 행. 정책 등록, 조정 기록, 수동 종결, 포기, 마감의 준비 트랜잭션은 첫 문장으로 작업 시작 잠금을 잡는다(Task 2의 `JobStartLock`). 이 트랜잭션들의 격리 수준은 `READ_COMMITTED`다(`SettlementJobRunner`의 시작 트랜잭션과 같은 이유). 청크·종료 트랜잭션과 대사의 쓰기는 지금처럼 `RunGuard.requireOwned`로 시작하고 작업 시작 잠금을 잡지 않는다.
- **삽입만 하는 테이블**(`settlement_item`, `settlement_item_line`, `settlement_adjustment`, `issue_closure`): 엔티티의 모든 컬럼이 `updatable = false`이고 생성 뒤 값을 바꾸는 메서드가 없다. 리포지토리에 `@Modifying` 갱신이 없다. 지우는 것은 포기 명령이 `PREPARED` 회차의 항목·행을 지우는 한 곳뿐이다.
- `settlement_run`의 전이는 `PREPARED → CLOSED`, `PREPARED → ABORTED`뿐이다. `settlement_run_target`에서 바뀌는 컬럼은 `processed`뿐이다.
- `source_ref`: 그룹 항목·대상 `SourceRef.of("PAYOUT", provider, payoutGroupId)`, 조정 항목·대상 `SourceRef.of("ADJ", adjustmentRef)`, 수동 종결의 `resolution_ref`는 `SourceRef.of("CLOSURE", issueClosureId)`.
- **해시**(설계 5.7 전문이 기준이다): 아래 텍스트의 UTF-8 바이트의 SHA-256, 소문자 16진수 64자. 줄 끝은 LF. `G`는 (`provider`, `payoutGroupId`)의 UTF-8 바이트 순, 각 `G` 바로 뒤에 그 그룹의 `L`이 `externalAcquisitionId` 바이트 순, 그 뒤에 `A`가 `adjustmentRef` 바이트 순. 날짜 `YYYY-MM-DD`, 정수는 구분 기호 없는 10진수, `feeRate`는 소수 여섯 자리, `counted`는 `1`·`0`, 빈 값은 빈 문자열, 문자열 안의 `\`·`|`·LF·CR은 `\\`·`\|`·`\n`·`\r`.

  ```
  PAYMENTLAB-SETTLEMENT-SNAPSHOT/1
  RUN|{businessDate}|{revision}|{policyVersion}
  G|{provider}|{payoutGroupId}|{expectedDate}|{payoutStatus}|{purchaseSum}|{refundSum}|{ourNet}|{feeRate}|{ourFee}|{payoutNet}|{payoutFee}|{payoutGross}|{expectedDeposit}|{closedIssueCount}
  L|{externalAcquisitionId}|{requestId}|{kind}|{resultAmount}|{requestAmount}|{counted}|{exclusion}
  A|{adjustmentRef}|{provider}|{payoutGroupId}|{externalAcquisitionId}|{amount}|{reason}
  ```

- **응답 코드**(전부 `OpsErrorCode`에 더한다): 409 `SETTLEMENT_CLOSE_IN_PROGRESS`·`SETTLEMENT_CLOSE_NOT_READY`·`SETTLEMENT_CLOSE_NOT_ABORTABLE`·`ADJUSTMENT_REF_CONFLICT`·`ISSUE_NOT_OPEN`·`FEE_POLICY_VERSION_CONFLICT`, 404 `SETTLEMENT_CLOSE_NOT_FOUND`·`SETTLEMENT_ITEM_NOT_FOUND`·`ADJUSTMENT_NOT_FOUND`. `RunLostException`은 지금처럼 500이다.
- **운영 감사 로그**(`ops_audit_log`: `action`·`target_type` 32자, 상태 16자, `target_id`는 숫자): 상태를 바꾼 명령만, 재전송으로 아무것도 바꾸지 않았으면 남기지 않는다. 명령과 같은 트랜잭션에 쓴다(`OpsPointEarnTransaction`과 같은 방식). 작업 실행(`POST /jobs`)은 지금처럼 `settlement_job_run`이 기록이다.

  | 명령 | `action` | `target_type` | `target_id` | 상태 |
  |---|---|---|---|---|
  | 정책 버전 등록 | `REGISTER_FEE_POLICY` | `FEE_POLICY_VERSION` | 버전 행의 `seq` | `NONE` → `REGISTERED` |
  | 이슈 수동 종결 | `CLOSE_ISSUE` | `RECONCILIATION_ISSUE` | 이슈 ID | `OPEN` → `CLOSED` |
  | 회차 포기 | `ABORT_SETTLEMENT_CLOSE` | `SETTLEMENT_RUN` | 회차 ID | `PREPARED` → `ABORTED` |
  | 조정 기록 | `RECORD_ADJUSTMENT` | `SETTLEMENT_ADJUSTMENT` | 조정 ID | `NONE` → `RECORDED` |

- 새 운영 API는 `ops/api/OpsSettlementCloseController`(`/v1/ops/settlement`)와 `ops/application/OpsSettlementCloseService`에 둔다. 컨트롤러를 `OpsErrorHandler`의 `assignableTypes`에 더한다. 요청 검증은 서비스가 하고 어긋나면 `INVALID_REQUEST`(400)다. 사유는 1~200자(코드 포인트), 공백뿐이면 400이다.
- 설정 `settlement.close.chunk-size`(기본 `20`, 1 이상. 어긋나면 기동 실패).
- **4a·4b 테스트 수정 원칙**(설계 6장 "4a·4b 회귀"): 허용하는 수정은 (1) 수수료 정책을 읽는 방식에 따른 준비 코드와 `FeePolicyReaderTest`, (2) `settlement_policy_version.active`를 직접 다루던 테스트, (3) 이 계획이 이름을 적은 변경이다. 이슈 유형·상태·건수에 대한 4a·4b의 기대는 바꾸지 않는다. 그 밖의 기존 테스트가 깨지면 고치지 말고 멈추고 보고한다. 고친 테스트의 이름을 커밋 메시지 본문에 남긴다(Task 9가 결정 기록에 모은다).
- 테스트 정리: `IntegrationTest`가 새 테이블을 비우고 수수료 정책을 시드로 되돌린다(Task 1). 테스트가 정책을 바꾼 뒤 따로 되돌릴 필요가 없다.
- 각 Task가 끝날 때 `./gradlew --offline :test` 전체가 통과해야 한다. 앱 `:test`는 mock-gateway를 입력으로 잡지 않으므로 Task 9의 마지막 확인은 `./gradlew --offline :mock-gateway:test --rerun :test --rerun`이고, 결과는 `build/test-results/test/*.xml`의 합계로 확인한다.

## Review Focus

1. 같은 `adjustmentRef`의 조정을 동시에 두 번 전송 → 한쪽 201, 다른 쪽 200, 조정 1건·감사 로그 1건. 500이 아니다. → Task 7 `OpsSettlementCloseApiTest.concurrentSameRefAdjustmentsCreateOne`(두 스레드가 API를 부른다).
2. 지급 그룹 ID에 `|`·`:`·`%`·공백·`\`가 들어 있거나 64자인 그룹, 사유에 줄바꿈과 이모지가 든 조정 → 정상 마감되고, 저장된 해시가 테스트가 직접 만든 텍스트의 해시와 같고, 항목 조회가 그 ID로 된다. → Task 6 `oddIdentifiersCloseAndHashMatchesExpectedText`, Task 8 `itemDetailAcceptsOddGroupIds`.
3. 조정 금액이 `0`, `1.5`, `9223372036854775808`, 없음 → 400이고 조정 0건. `-9223372036854775808`은 201이고 해시 텍스트에 그 값 그대로 들어간다. → Task 7 `rejectsMalformedAmountsAndAcceptsLongMin`, Task 6 `SnapshotHashTest.longMinValueAmount`.
4. 정책 등록의 `rates`에 같은 결제사가 두 번, 설정에 없는 결제사, `0.0150000`(적힌 자릿수가 일곱), `null` 요율 → 400이고 버전·요율 행 0건. `1e-2`는 0.01로 받는다. → Task 2 `rejectsMalformedRatesWithoutStoringAnything`.
5. 없는 회차 ID·이미 `CLOSED`/`ABORTED`인 회차의 포기, `GET /closes/0`·`/closes/abc`, 없는 그룹의 항목 조회 → 404·409·400이고 500이 아니다. 아무것도 바뀌지 않는다. → Task 6 `abortOfUnknownOrFinishedRunIsNotServerError`, Task 8 `closeLookupsWithBadIdsAreClientErrors`.

---

### Task 1: V11 스키마와 수수료 정책의 적용 시작일 (설계 §5.2, §5.5 "적용 버전"·"그룹의 정책" 2, §6 F-1·F-2·F-5)

**Files:**
- Create: `src/main/resources/db/migration/V11__settlement_close.sql`, `settlement/infrastructure/GroupPolicyResolver.java`, `src/test/java/com/paymentlab/support/TestFeePolicies.java`
- Modify: `settlement/infrastructure/FeePolicyReader.java`, `settlement/infrastructure/PayoutGroupFactsReader.java`, `settlement/application/DepositReconciler.java`, `settlement/application/PayoutGroupFacts.java`·`settlement/domain/FeePolicy.java`(Javadoc의 "활성"만), `shared/logging/SqlFailureSummary.java`(제약 이름 표), `src/test/java/com/paymentlab/support/IntegrationTest.java`
- Test: `settlement/infrastructure/SettlementMigrationTest.java`, `SettlementSchemaTest.java`, `FeePolicyReaderTest.java`, `settlement/application/DepositReconcileTest.java`

**Interfaces:**
- Produces:
  - V11. 식별자 문자열 컬럼은 `CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`(아래 `bin`으로 줄여 적는다). 새 테이블:

    ```sql
    CREATE TABLE settlement_run (
        id BIGINT NOT NULL AUTO_INCREMENT, business_date DATE NOT NULL, revision INT NOT NULL,
        status VARCHAR(16) NOT NULL, policy_version VARCHAR(32) bin NULL, snapshot_hash VARCHAR(64) NULL,
        item_count INT NOT NULL,
        prepared_by VARCHAR(64) bin NOT NULL, prepare_reason VARCHAR(200) NOT NULL, prepared_at DATETIME(6) NOT NULL,
        closed_at DATETIME(6) NULL,
        aborted_by VARCHAR(64) bin NULL, abort_reason VARCHAR(200) NULL, aborted_at DATETIME(6) NULL,
        prepared_marker TINYINT GENERATED ALWAYS AS (CASE WHEN status = 'PREPARED' THEN 1 END) STORED,
        PRIMARY KEY (id),
        CONSTRAINT uk_settlement_run_revision UNIQUE (business_date, revision),
        CONSTRAINT uk_settlement_run_prepared UNIQUE (prepared_marker),
        CONSTRAINT chk_settlement_run_status CHECK (status IN ('PREPARED', 'CLOSED', 'ABORTED')),
        CONSTRAINT chk_settlement_run_hash CHECK ((status = 'CLOSED') = (snapshot_hash IS NOT NULL))
    );
    CREATE TABLE settlement_run_target (
        id BIGINT NOT NULL AUTO_INCREMENT, run_id BIGINT NOT NULL, source_ref VARCHAR(400) bin NOT NULL,
        kind VARCHAR(16) NOT NULL, disposition VARCHAR(16) NOT NULL, exclusion_reason VARCHAR(32) NULL,
        provider VARCHAR(16) bin NULL, payout_group_id VARCHAR(64) bin NULL, adjustment_id BIGINT NULL,
        open_issue_count INT NOT NULL, closed_issue_count INT NOT NULL, processed BOOLEAN NOT NULL,
        PRIMARY KEY (id),
        CONSTRAINT fk_settlement_run_target_run FOREIGN KEY (run_id) REFERENCES settlement_run (id),
        CONSTRAINT uk_settlement_run_target UNIQUE (run_id, source_ref),
        CONSTRAINT chk_settlement_run_target_reason CHECK ((disposition = 'EXCLUDED') = (exclusion_reason IS NOT NULL))
    );
    CREATE TABLE settlement_item (
        id BIGINT NOT NULL AUTO_INCREMENT, run_id BIGINT NOT NULL, kind VARCHAR(16) NOT NULL,
        source_ref VARCHAR(400) bin NOT NULL,
        provider VARCHAR(16) bin NOT NULL, payout_group_id VARCHAR(64) bin NOT NULL,
        expected_date DATE NULL, payout_status VARCHAR(16) NULL,
        purchase_sum BIGINT NULL, refund_sum BIGINT NULL, our_net BIGINT NULL,
        policy_version VARCHAR(32) bin NULL, fee_rate DECIMAL(7,6) NULL, our_fee BIGINT NULL,
        payout_net BIGINT NULL, payout_fee BIGINT NULL, payout_gross BIGINT NULL, expected_deposit BIGINT NULL,
        closed_issue_count INT NULL,
        adjustment_id BIGINT NULL, adjustment_ref VARCHAR(64) bin NULL,
        external_acquisition_id VARCHAR(64) bin NULL, amount BIGINT NULL, reason VARCHAR(200) NULL,
        created_at DATETIME(6) NOT NULL,
        PRIMARY KEY (id),
        CONSTRAINT fk_settlement_item_run FOREIGN KEY (run_id) REFERENCES settlement_run (id),
        CONSTRAINT uk_settlement_item_source_ref UNIQUE (source_ref),
        CONSTRAINT uk_settlement_item_adjustment UNIQUE (adjustment_id),
        CONSTRAINT chk_settlement_item_kind CHECK (
            (kind = 'GROUP' AND our_net IS NOT NULL AND policy_version IS NOT NULL AND adjustment_id IS NULL)
            OR (kind = 'ADJUSTMENT' AND adjustment_id IS NOT NULL AND amount IS NOT NULL AND our_net IS NULL)),
        INDEX idx_settlement_item_group (provider, payout_group_id, kind)
    );
    CREATE TABLE settlement_item_line (
        id BIGINT NOT NULL AUTO_INCREMENT, item_id BIGINT NOT NULL,
        external_acquisition_id VARCHAR(64) bin NOT NULL, request_id VARCHAR(64) bin NOT NULL,
        kind VARCHAR(16) NOT NULL, result_amount BIGINT NOT NULL, request_amount BIGINT NULL,
        payment_entry_id BIGINT NULL, payment_id BIGINT NULL, counted BOOLEAN NOT NULL, exclusion VARCHAR(32) NULL,
        acquisition_record_id BIGINT NOT NULL,
        PRIMARY KEY (id),
        CONSTRAINT fk_settlement_item_line_item FOREIGN KEY (item_id) REFERENCES settlement_item (id),
        CONSTRAINT uk_settlement_item_line UNIQUE (item_id, external_acquisition_id)
    );
    CREATE TABLE settlement_adjustment (
        id BIGINT NOT NULL AUTO_INCREMENT, adjustment_ref VARCHAR(64) bin NOT NULL,
        target_item_id BIGINT NOT NULL, target_line_id BIGINT NULL,
        amount BIGINT NOT NULL, reason VARCHAR(200) NOT NULL,
        created_by VARCHAR(64) bin NOT NULL, created_at DATETIME(6) NOT NULL,
        PRIMARY KEY (id),
        CONSTRAINT uk_settlement_adjustment_ref UNIQUE (adjustment_ref),
        CONSTRAINT fk_settlement_adjustment_item FOREIGN KEY (target_item_id) REFERENCES settlement_item (id),
        CONSTRAINT fk_settlement_adjustment_line FOREIGN KEY (target_line_id) REFERENCES settlement_item_line (id),
        CONSTRAINT chk_settlement_adjustment_amount CHECK (amount <> 0)
    );
    CREATE TABLE issue_closure (
        id BIGINT NOT NULL AUTO_INCREMENT, issue_id BIGINT NOT NULL,
        expected_amount BIGINT NULL, actual_amount BIGINT NULL, reason VARCHAR(200) NOT NULL,
        adjustment_id BIGINT NULL, closed_by VARCHAR(64) bin NOT NULL, closed_at DATETIME(6) NOT NULL,
        PRIMARY KEY (id),
        CONSTRAINT fk_issue_closure_issue FOREIGN KEY (issue_id) REFERENCES reconciliation_issue (id),
        CONSTRAINT fk_issue_closure_adjustment FOREIGN KEY (adjustment_id) REFERENCES settlement_adjustment (id),
        INDEX idx_issue_closure_issue (issue_id)
    );
    ```

    `settlement_item.adjustment_id`에는 외래키를 두지 않는다(`settlement_adjustment.target_item_id`와 순환하지 않게). 조정은 지우지 않고 유일 키가 있으므로 참조가 깨지지 않는다.
  - V11의 `settlement_policy_version` 변경. 결과 컬럼은 `version`, `created_at`(그대로), `effective_from DATE NOT NULL`, `seq BIGINT NOT NULL AUTO_INCREMENT`(유일 키 `uk_settlement_policy_version_seq`. 등록 순서), `registered_by VARCHAR(64) bin NOT NULL`, `reason VARCHAR(200) NOT NULL`, `reconciled_at DATETIME(6) NULL`이다. `active`, `active_marker`, `uk_settlement_policy_version_active`는 없앤다. 기존 행은 `effective_from = '1970-01-01'`, `registered_by = 'migration'`, `reason = 'V10 시드'`, `reconciled_at = created_at`. 맨 앞에서 활성이 아닌 행이 있으면 실패한다(V10의 `chk_import_file_v10_no_loading`처럼 `CHECK (active = TRUE)`를 `chk_settlement_policy_version_v11_all_active`라는 이름으로 더했다가 바로 지운다). `settlement_policy_version.version`과 `settlement_fee_rule.version`은 V10이 서버 기본 정렬(`utf8mb4_0900_ai_ci`)로 만들었다. V11이 둘 다 `VARCHAR(32) bin`으로 바꾼다(외래키 `fk_settlement_fee_rule_version`을 지우고 두 컬럼을 바꾼 뒤 다시 건다). 그래야 대소문자만 다른 버전이 다른 버전이다. 문장 순서는 구현자가 정한다.
  - `FeePolicyReader`: `active()`를 없애고 아래를 둔다.
    - `FeePolicy applicableOn(LocalDate businessDate)`: `effective_from <= businessDate`인 버전 가운데 `effective_from`이 가장 늦고, 같으면 `seq`가 가장 큰 것과 그 요율. 없으면 `FeePolicy.none()`.
    - `Optional<FeePolicy> byVersion(String version)`.
  - `GroupPolicyResolver.policyFor(PayoutGroupKey key, LocalDate acquisitionDate) -> FeePolicy`: 이 Task에서는 `feePolicies.applicableOn(acquisitionDate)`를 돌려준다(Task 6이 마감된 그룹의 고정을 더한다).
  - `PayoutGroupFactsReader.detail(PayoutGroupKey key, LocalDate today)`: 그룹의 매입 영업일(지급 예정이 있으면 `payout.businessDate()`, 없으면 가장 이른 매입 영업일)로 `GroupPolicyResolver.policyFor`를 불러 정한 정책으로 읽는다. `detail(key, today, FeePolicy policy)`는 그대로 둔다(마감이 고정한 정책으로 부른다).
  - `DepositReconciler`: `feePolicies.active()`를 없애고 그룹마다 `reader.detail(key, scope.today())`를 부른다.
  - `TestFeePolicies`(`@TestComponent`, `IntegrationTest`의 `@Import`에 더하고 `protected TestFeePolicies feePolicies`로 주입): `void register(String version, LocalDate effectiveFrom, Map<String, String> rates)`(SQL로 직접 넣는다. `reconciled_at`은 비운다), `void markAllReconciled()`, `void restoreSeed()`(버전 `1` 말고는 요율과 함께 지우고, 버전 `1`의 `effective_from = '1970-01-01'`, `reconciled_at = created_at`, 요율 A·B `0.015000`으로 되돌린다).
  - `IntegrationTest`: `TABLES_IN_DELETE_ORDER`의 맨 앞에 `"issue_closure", "settlement_adjustment", "settlement_item_line", "settlement_item", "settlement_run_target", "settlement_run"`을 더하고, `cleanUp()`이 `feePolicies.restoreSeed()`를 부른다.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementMigrationTest — 기존 V10 테스트 셋은 flyway().target("10")으로 올리게 고친다(대상 버전만 바꾼다)
@Test void v11FailsAndChangesNothingWhenInactivePolicyVersionExists() { /* V10까지 올린 뒤 active = FALSE 행을 넣는다. migrate는 chk_settlement_policy_version_v11_all_active로 실패, effective_from 컬럼 0개, settlement_run 테이블 0개. 그 행을 지우고 repair·migrate하면 성공 */ }
@Test void v11KeepsSeedFromEpochAndAlreadyReconciled() { /* F-5: 버전 1의 effective_from = 1970-01-01, reconciled_at = created_at, registered_by = migration. active 컬럼 0개 */ }
// SettlementSchemaTest — uk_settlement_policy_version_active를 확인하던 테스트를 지우고 아래로 바꾼다
@Test void onlyOnePreparedRunCanExist() { /* PREPARED 두 행 → uk_settlement_run_prepared. CLOSED·ABORTED는 여럿 가능 */ }
@Test void revisionIsUniquePerBusinessDate() {}
@Test void closedRunNeedsHashAndOthersMustNotHaveOne() { /* chk_settlement_run_hash */ }
@Test void sameSourceRefCannotBeItemTwice() { /* 다른 회차여도 uk_settlement_item_source_ref */ }
@Test void adjustmentAmountCannotBeZero() {}
@Test void policyVersionsDifferingOnlyInCaseAreDistinctRows() { /* "v2"와 "V2"가 둘 다 들어가고, 요율 행의 외래키가 각자의 버전을 가리킨다 */ }
@Test void excludedTargetNeedsReasonAndIncludedMustNotHaveOne() {}
// FeePolicyReaderTest — active()를 부르던 테스트를 아래로 바꾼다
@Test void seedAppliesToEveryDate() { /* 1970-01-01과 오늘 모두 버전 "1", A·B 0.015000 */ }
@Test void versionAppliesFromItsEffectiveDate() { /* F-1: 1(1970-01-01), 2(D), 3(D+5) → D−1은 1, D와 D+4는 2, D+5는 3 */ }
@Test void laterRegistrationWinsOnSameEffectiveDate() { /* F-2 */ }
@Test void dateBeforeEveryVersionHasNoPolicy() { /* 버전 1의 effective_from을 D로 옮기면 D−1은 FeePolicy.none() */ }
@Test void missingProviderHasNoRate() { /* 기존 테스트. 읽는 메서드만 applicableOn으로 */ }
@Test void byVersionReadsThatVersionRegardlessOfDate() {}
// DepositReconcileTest
@Test void feeIsJudgedWithVersionApplicableOnAcquisitionDate() { /* cleanGroup() 뒤 버전 2(A 0.020000)를 effectiveFrom = NEXT_DAY로 넣고 그 그룹만 다시 판정 → FEE_MISMATCH 없음. 버전 3(A 0.020000)을 effectiveFrom = DAY로 넣고 다시 판정 → FEE_MISMATCH OPEN, 예상 1,600(AMOUNT 80,000의 2%), 실제 FEE(1,200), detail에 policyVersion=3;feeRate=0.020000 */ }
```

`active` 컬럼을 쓰던 기존 테스트 코드는 이 Task에서 모두 없앤다(`grep -rn "active" src/test/java/com/paymentlab/settlement`에 `settlement_policy_version`을 다루는 줄이 남지 않아야 한다. V10까지만 올리는 `SettlementMigrationTest`의 `WHERE active`는 남는다).
- `FeePolicyReaderTest`: `@AfterEach restoreSeedPolicy()`를 지운다(기반 클래스가 되돌린다). `UPDATE ... SET active = FALSE`로 준비하던 테스트는 위 `dateBeforeEveryVersionHasNoPolicy`로 바뀐다.
- `SettlementSchemaTest`: `onlyOnePolicyVersionCanBeActive`와 도우미 `insertPolicy(String, boolean)`를 지운다.
- `DepositReconcileTest`: `@AfterEach restoreSeedPolicy()`를 지운다. 활성 버전을 없애던 테스트(`UPDATE settlement_policy_version SET active = FALSE`)는 `UPDATE settlement_policy_version SET effective_from = '9999-12-31'`로 준비를 바꾸고 이름을 `noApplicablePolicyRaisesFeeMismatchNotFailure`로 고친다. 기대는 그대로다.

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SettlementMigrationTest' --tests '*SettlementSchemaTest' --tests '*FeePolicyReaderTest'` → 컴파일 실패 또는 FAIL.
- [ ] **Step 3: 구현** — 위 Interfaces. `SqlFailureSummary`의 제약 이름 표에서 `uk_settlement_policy_version_active`를 지우고 V11의 유일 키 이름을 더한다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "V11 스키마와 수수료 정책의 적용 시작일". 본문에 고친 테스트 이름.

---

### Task 2: 정책 버전 등록과 대사의 재평가 묶음 (설계 §5.5 "등록"·"등록에 따른 재평가", §5.9 `fee-policies`, §6 F-3·F-4, T11-b·b''의 대사 부분)

**Files:**
- Create: `settlement/application/JobStartLock.java`, `FeePolicyRegistrar.java`, `FeePolicyVersionConflictException.java`, `ops/api/OpsSettlementCloseController.java`, `ops/api/FeePolicyRequest.java`, `ops/application/OpsSettlementCloseService.java`, `ops/application/OpsSettlementCloseTransaction.java`, `ops/application/FeePolicyView.java`
- Modify: `settlement/application/SettlementJobRunner.java`(`JobStartLock` 사용), `settlement/infrastructure/FeePolicyReader.java`, `ReconcileTargetReader.java`, `settlement/batch/ReconcileJob.java`, `ops/api/OpsErrorHandler.java`, `OpsProblems.java`, `ops/application/OpsErrorCode.java`, `ops/domain/OpsAuditLog.java`(상수)
- Test: `settlement/application/FeePolicyRegistrarTest.java`(신규), `settlement/batch/ReconcileJobTest.java`, `ops/api/OpsSettlementCloseApiTest.java`(신규. `@AutoConfigureMockMvc`로 `IntegrationTest`를 상속한다. `OpsSettlementApiTest`의 파일 크기 상한 설정은 가져오지 않는다)

**Interfaces:**
- Consumes: Task 1의 `FeePolicyReader`, `TestFeePolicies`.
- Produces:
  - `JobStartLock`(`@Component`, `@Transactional(propagation = MANDATORY)`): `Instant acquire()`(`repository.lockJobStart()` 뒤에 구한 지금 시각을 마이크로초로 잘라 돌려준다), `Instant acquireAndAbandonExpired()`(잠근 **뒤에** 시각을 구해, lease가 지난 `RUNNING` 실행을 `SettlementJobRunner.start`가 하던 그대로 `ABANDONED`로 바꾸고 그 시각을 돌려준다. 잠금을 기다리는 동안 지난 lease도 만료로 본다), `boolean isRunning(JobType type)`(`RUNNING` 실행 가운데 그 종류가 있는지). `Clock`을 주입받는다. `SettlementJobRunner.start`의 앞부분을 이것으로 옮기고 돌려받은 시각을 쓴다. 동작은 바뀌지 않는다. 이 잠금을 잡는 명령은 시각을 인자로 받지 않고 여기서 돌려받은 시각을 기록에 쓴다.
  - `FeePolicyReader`: `record PendingVersion(String version, LocalDate effectiveFrom)`, `List<PendingVersion> unreconciled()`(`reconciled_at IS NULL`, `seq` 순), `record VersionRow(String version, LocalDate effectiveFrom, long seq, Map<String, BigDecimal> rates, String registeredBy, String reason, Instant createdAt, Instant reconciledAt)`, `List<VersionRow> all()`(`seq` 순).
  - `FeePolicyRegistrar`:
    - `record Registration(String version, LocalDate effectiveFrom, Map<String, BigDecimal> rates, String reason)`, `record Registered(long seq, boolean created)`.
    - `@Transactional(isolation = READ_COMMITTED) Registered register(Registration registration, String operatorId)`: `JobStartLock.acquire()` 뒤, 같은 `version`이 없으면 버전 행(`created_at`은 지금, `reconciled_at`은 NULL)과 요율 행을 넣고 `created = true`. 있으면 `effectiveFrom`과 요율(결제사 집합과 값. 값은 `compareTo`로 비교)이 같을 때 `created = false`, 다르면 `FeePolicyVersionConflictException`. `reason`과 실행자는 비교하지 않는다.
    - `@Transactional(propagation = MANDATORY) void markReconciled(Collection<String> versions, Instant now)`: 아직 `reconciled_at`이 빈 행만 채운다.
  - `ReconcileTargetReader.collect(LocalDate businessDate, Instant lastSuccessfulStart, LocalDate policyEffectiveFrom)`: `policyEffectiveFrom`이 null이 아니면 `payoutGroups`에 "`LOADED` 파일의 `payout_record` 가운데 `business_date >= policyEffectiveFrom`이고, `CLOSED` 회차의 그룹 항목(`settlement_item.kind = 'GROUP'`, 같은 `provider`·`payout_group_id`)에 없는 그룹"을 더한다. 기존 두 인자 메서드는 `collect(businessDate, lastSuccessfulStart, null)`로 남긴다.
  - `ReconcileJob.run`: 본문 맨 앞에서 `feePolicies.unreconciled()`를 읽어 두고, 그 가운데 가장 이른 `effectiveFrom`(없으면 null)을 `collect`에 넘긴다. 종료 트랜잭션에서 파일 표시와 함께 `registrar.markReconciled(읽어 둔 버전들, now)`. 실행 요약의 키는 바꾸지 않는다(`missingFilesAreWaitingThenOpenThenResolved`가 여섯 키를 정확히 비교한다).
  - 운영 API(`OpsSettlementCloseController`):
    - `POST /fee-policies` 본문 `FeePolicyRequest(String version, String effectiveFrom, List<Rate> rates, String reason)`, `Rate(String provider, BigDecimal feeRate)`. 새 버전 201, 같은 내용 200. 응답은 `FeePolicyView`.
    - `GET /fee-policies` → `{"items": [FeePolicyView...]}`(`seq` 순). `FeePolicyView(String version, LocalDate effectiveFrom, long seq, List<Rate> rates, String registeredBy, String reason, Instant registeredAt, Instant reconciledAt)`.
    - 검증(400): `version` 1~32자(공백뿐이면 안 됨), `effectiveFrom`은 `OpsSettlementService.parseDate`, `rates` 하나 이상, 결제사는 `settlementProviders`에 있고 목록 안에서 중복 없음, `feeRate`는 null이 아니며 `signum() >= 0`, `compareTo(BigDecimal.ONE) < 0`, `scale() <= 6`(적힌 자릿수로 본다. `0.0150000`은 400, `1e-2`는 `scale()`이 2라 받는다), 사유.
    - 409 `FEE_POLICY_VERSION_CONFLICT`.
  - `OpsSettlementCloseTransaction`(`@Component`): 명령과 감사 로그를 한 트랜잭션으로 묶는다. 이 Task에서는 `@Transactional(isolation = READ_COMMITTED) FeePolicyRegistrar.Registered registerFeePolicy(Registration registration, String operatorId)`. 감사 로그의 시각은 그 트랜잭션에서 구한다.

- [ ] **Step 1: 실패 테스트**

```java
// FeePolicyRegistrarTest
@Test void registersVersionWithRatesOperatorAndReason() { /* seq가 버전 1보다 크다. reconciled_at은 NULL */ }
@Test void sameContentReplayReturnsExistingWithoutChange() { /* F-3: created = false, 행 수 그대로. reason이 달라도 같은 내용이다 */ }
@Test void differentRateOrEffectiveDateConflicts() { /* F-3: FeePolicyVersionConflictException, 기존 행 그대로 */ }
@Test void rateEqualByValueIsSameContent() { /* 0.02와 0.020000 */ }
@Test void versionDifferingOnlyInCaseIsANewVersion() { /* "v2" 뒤 "V2"를 다른 요율로 → created = true, 충돌이 아니다 */ }
// ReconcileJobTest
@Test void policyRegistrationReevaluatesUnclosedGroupsFromEffectiveDate() { /* T11-b: 지급 예정·최종본·전액 입금으로 열린 이슈 0건인 그룹. 버전 2(A 0.020000, effectiveFrom = DAY)를 등록. 새 원천·청구 변화 없이 다른 영업일로 대사 → 요약 payoutGroups ≥ 1, FEE_MISMATCH OPEN(예상은 순매입액의 2%, 실제는 지급 예정의 수수료, detail에 policyVersion=2). 버전 2의 reconciled_at이 채워진다 */ }
@Test void groupsBeforeEffectiveDateAreNotReevaluated() { /* effectiveFrom = NEXT_DAY면 DAY의 그룹은 대상이 아니다(payoutGroups 0) */ }
@Test void registrationAfterTargetCollectionStaysUnreconciled() { /* T11-b'': 훅은 대사 스레드를 래치로 멈추는 데만 쓴다(beforeIssueWrite는 IssueRecorder.apply의 트랜잭션 안에서 불리므로 훅 스레드에서 등록하면 그 트랜잭션에 참여한다). 대사가 멈춘 동안 다른 스레드에서 버전 2를 등록해 커밋을 확인한 뒤 대사를 푼다. 대사는 성공하고 버전 2의 reconciled_at은 NULL. 다음 대사가 평가하고 채운다 */ }
@Test void failedReconcileDoesNotMarkVersions() { /* 재조정기 하나가 예외 → reconciled_at NULL */ }
// OpsSettlementCloseApiTest
@Test void registersFeePolicyAndListsIt() { /* 201, GET 목록에 버전 1과 새 버전. ops_audit_log 1건(REGISTER_FEE_POLICY, target_id = seq) */ }
@Test void replayIs200AndChangedContentIs409() { /* F-3. 재전송은 감사 로그를 더 남기지 않는다 */ }
@Test void rejectsMalformedRatesWithoutStoringAnything() { /* F-4와 Review Focus 4: 음수, 1, 0.0000001, 0.0150000, 빈 rates, 같은 결제사 두 번, 설정에 없는 결제사, null 요율 → 400이고 settlement_policy_version·settlement_fee_rule 행 수 그대로. 1e-2는 201이고 0.010000으로 저장된다 */ }
@Test void rejectsBadVersionDateAndReason() { /* 빈 version, 33자, 잘못된 날짜, 빈 사유, 201자 사유 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*FeePolicyRegistrarTest' --tests '*OpsSettlementCloseApiTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `OpsErrorCode`에 `FEE_POLICY_VERSION_CONFLICT`를 더하고 `OpsProblems`의 두 `switch`에 반영한다(409, "같은 버전이 다른 내용으로 이미 등록되었습니다"). 정책 버전의 감사 로그 대상은 숫자 ID가 없어 `seq`를 쓴다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS. `SettlementJobRunnerTest`가 그대로 통과해야 한다(`JobStartLock`으로 옮긴 것이 동작을 바꾸지 않았다).
- [ ] **Step 5: 커밋** — "수수료 정책 버전 등록과 대사의 재평가 묶음".

---

### Task 3: 이슈 수동 종결 (설계 §5.6, §5.9 `issues`·`payout-groups`, §6 M-1~M-4·C-13·C-16)

**Files:**
- Create: `settlement/domain/IssueClosure.java`, `SettlementAdjustment.java`, `settlement/infrastructure/IssueClosureRepository.java`, `SettlementAdjustmentRepository.java`, `settlement/application/IssueCloseService.java`, `IssueNotFoundException.java`, `IssueNotOpenException.java`, `AdjustmentNotFoundException.java`, `ops/api/IssueCloseRequest.java`
- Modify: `settlement/domain/IssueStatus.java`, `ReconciliationIssue.java`, `settlement/infrastructure/ReconciliationIssueRepository.java`, `ReconcileTargetReader.java`, `settlement/application/InternalCheckReconciler.java`, `SourceArrivalReconciler.java`, `settlement/application/SettlementJobRunningException.java`(메시지를 받는 생성자), `ops/application/OpsSettlementService.java`(이슈 뷰, 미해결 집계), `SettlementIssueView.java`, `PayoutGroupSummaryView.java`(Javadoc), `OpsSettlementCloseService.java`, `OpsSettlementCloseTransaction.java`, `ops/api/OpsSettlementCloseController.java`, `OpsErrorHandler.java`, `OpsProblems.java`, `OpsErrorCode.java`, `OpsAuditLog.java`
- Test: `settlement/domain/ReconciliationIssueTest.java`, `InsertOnlyEntitiesTest.java`(신규), `settlement/application/IssueRecorderTest.java`, `IssueCloseServiceTest.java`(신규), `ReconcileTargetsTest.java`, `DepositReconcileTest.java`, `AcquisitionReconcileTest.java`, `settlement/batch/ReconcileJobTest.java`, `ops/api/OpsSettlementCloseApiTest.java`, `ops/api/OpsSettlementApiTest.java`(뒤의 둘은 미해결 판별식만)

**Interfaces:**
- Consumes: Task 2의 `JobStartLock`, `OpsSettlementCloseTransaction`.
- Produces:
  - `IssueStatus`에 `CLOSED`, `boolean isUnresolved()`(`WAITING`·`OPEN`), `static Set<IssueStatus> unresolved()`.
  - `ReconciliationIssue`:
    - `void closeManually(String closureRef, Instant now)`: `OPEN`이 아니면 `IllegalStateException`. `status = CLOSED`, `resolvedAt = now`, `resolutionRef = closureRef`. 금액·`detail`은 그대로 둔다.
    - `observe(Verdict.Raise, Instant)`: `CLOSED`이고 판정의 예상·실제 금액이 이슈에 적힌 값과 같으면(`Objects.equals`, 둘 다 null도 같다) `lastSeenAt`만 바꾼다. 그 밖에는 지금과 같다(`CLOSED`에서 금액이 다르면 판정의 상태·금액·`detail`로 바뀌고 `resolvedAt`·`resolutionRef`가 비워진다).
    - `resolve(...)`: `RESOLVED`와 `CLOSED`면 아무것도 하지 않는다.
  - `IssueClosure`(삽입만): `static IssueClosure of(long issueId, Long expectedAmount, Long actualAmount, String reason, Long adjustmentId, String closedBy, Instant now)`, 접근자. `IssueClosureRepository`: `List<IssueClosure> findByIssueIdInOrderById(Collection<Long> issueIds)`.
  - `SettlementAdjustment`(삽입만. Task 7이 명령을 더한다): `static SettlementAdjustment record(String adjustmentRef, long targetItemId, Long targetLineId, long amount, String reason, String createdBy, Instant now)`, 접근자 `id()`, `adjustmentRef()`, `targetItemId()`, `targetLineId()`, `amount()`, `reason()`, `createdBy()`, `createdAt()`. `SettlementAdjustmentRepository`: `Optional<SettlementAdjustment> findByAdjustmentRef(String adjustmentRef)`.
  - `ReconciliationIssueRepository`: `findOpenExcluding`을 `findReevaluatedExcluding(IssueType excluded)`로 바꾼다(`WAITING`·`OPEN`·`CLOSED` 가운데 `excluded` 유형을 뺀 것). `countByStageAndSourceRefAndStatusNot`을 `countByStageAndSourceRefAndStatusIn(IssueStage, String, Collection<IssueStatus>)`으로 바꾼다. `@Lock(PESSIMISTIC_WRITE) Optional<ReconciliationIssue> findForUpdateById(long id)`를 더한다.
  - `ReconcileTargetReader.collect`, `InternalCheckReconciler`, `SourceArrivalReconciler`: `findOpenExcluding`을 부르던 세 곳 모두 `findReevaluatedExcluding(SOURCE_CONFLICT)`로 바꾼다. 닫힌 `SOURCE_FILE_MISSING`·`ORPHAN_POINT_RESERVATION`도 다시 평가된다(해소 판정이면 `CLOSED` 그대로, 금액이 없는 유형이라 발견이어도 `CLOSED` 그대로다).
  - `IssueCloseService.close(long issueId, String reason, String adjustmentRef, String operatorId) -> IssueClosure`(`@Transactional(isolation = READ_COMMITTED)`). 순서: `now = JobStartLock.acquireAndAbandonExpired()` → `isRunning(JobType.RECONCILE)`면 `SettlementJobRunningException` → 이슈를 잠가 읽는다(없으면 `IssueNotFoundException`) → `OPEN`이 아니면 `IssueNotOpenException` → `adjustmentRef`가 null이 아니면 조정을 찾는다(없으면 `AdjustmentNotFoundException`) → `IssueClosure` 저장 → `issue.closeManually(SourceRef.of("CLOSURE", closure.id()), now)`.
  - 운영 API: `POST /issues/{id}/close` 본문 `IssueCloseRequest(String reason, String adjustmentRef)` → 200, 응답은 `SettlementIssueView`. `adjustmentRef`는 생략하거나 1~64자다. 404 `ISSUE_NOT_FOUND`·`ADJUSTMENT_NOT_FOUND`, 409 `ISSUE_NOT_OPEN`·`SETTLEMENT_JOB_RUNNING`. 감사 로그는 Global Constraints의 표.
  - `SettlementIssueView`에 맨 끝 필드 `List<Closure> closures`를 더한다. `Closure(String reason, String adjustmentRef, String closedBy, Instant closedAt)`, 오래된 것부터이고 없으면 빈 목록이다(다시 열린 이슈에도 남는다). `GET /issues?status=CLOSED`는 enum 바인딩으로 이미 받는다.
  - `OpsSettlementService.summary`: 열린 이슈 수를 `countByStageAndSourceRefAndStatusIn(..., IssueStatus.unresolved())`로 센다.

- [ ] **Step 1: 실패 테스트**

```java
// ReconciliationIssueTest
@Test void closeManuallyKeepsAmountsAndRecordsClosureRef() {}
@Test void closeManuallyRejectsWaitingResolvedAndClosed() {}
@Test void closedIssueIgnoresClear() { /* resolve 뒤에도 CLOSED, resolvedAt·resolutionRef 그대로 */ }
@Test void closedIssueStaysClosedOnSameAmountsAndOnlyMovesLastSeen() { /* 판정이 WAITING이어도, 둘 다 null인 금액도 같다. detail이 달라도 닫힌 채 */ }
@Test void closedIssueReopensOnDifferentAmounts() { /* 판정의 상태·금액·detail, resolvedAt·resolutionRef는 null, firstSeenAt은 그대로 */ }
// InsertOnlyEntitiesTest — 리플렉션으로 확인한다
@Test void insertOnlyEntitiesHaveNoUpdatableColumnOrMutator() { /* IssueClosure, SettlementAdjustment: @Id를 뺀 모든 영속 필드의 @Column이 updatable = false, public 메서드는 정적 생성 메서드와 인자 없는 접근자뿐 */ }
// IssueRecorderTest
@Test void closedIssueSurvivesClearAndSameAmountRaiseThroughRecorder() {}
@Test void closedIssueReopenedByRecorderKeepsItsClosureRow() {}
// IssueCloseServiceTest
@Test void closesOpenIssueWithClosureRow() { /* 종결 기록에 그때의 예상·실제 금액, 사유, 실행자. resolution_ref = CLOSURE:{id} */ }
@Test void rejectsWaitingResolvedClosedAndUnknown() { /* M-1: IssueNotOpenException 셋, IssueNotFoundException. issue_closure 0건 */ }
@Test void unknownAdjustmentRefIsRejected() { /* M-1: AdjustmentNotFoundException, 이슈는 OPEN 그대로 */ }
@Test void closeIsRejectedWhileReconcileRuns() { /* M-2: 대사가 hooks.beforeIssueWrite에서 멈춘 동안 SettlementJobRunningException. 대사는 끝까지 성공한다 */ }
@Test void expiredReconcileIsAbandonedThenCloseSucceeds() { /* RUNNING 대사 행의 lease가 지난 뒤 종결 → 그 실행 ABANDONED, 이슈 CLOSED */ }
@Test void leaseThatExpiresWhileWaitingForTheLockCountsAsExpired() { /* 다른 트랜잭션이 작업 시작 잠금을 쥔 동안 종결을 요청하고, 그 사이 시계를 lease 뒤로 옮긴 다음 잠금을 푼다 → 대사 실행 ABANDONED, 이슈 CLOSED */ }
@Test void closedNotDepositedStaysClosedAfterFullDeposit() { /* M-3 */ }
@Test void closedSourceConflictStaysClosedOnReimport() { /* M-4: 같은 파일 재적재 뒤에도 CLOSED, 이슈 수 그대로 */ }
// ReconcileTargetsTest
@Test void closedIssueUnitIsCollectedButClosedSourceConflictIsNot() {}
// ReconcileJobTest
@Test void closedFileMissingAndOrphanReservationStayClosedAfterReconcile() { /* 닫은 SOURCE_FILE_MISSING은 파일이 와도 안 와도 CLOSED, 닫은 ORPHAN_POINT_RESERVATION도 CLOSED. 종결 기록 그대로 */ }
// DepositReconcileTest
@Test void closedPayoutUnverifiedGroupIsReevaluatedWhenFinalArrivesWithoutItsRows() { /* C-13: 기존 emptyFinalFileReevaluatesGroupThroughOpenWaitingIssue의 준비를 따른다. PARTIAL만 적재하고 전액 입금까지 넣어, 기한 경과 뒤 그 그룹의 미해결 이슈가 PAYOUT_UNVERIFIED OPEN 하나뿐이게 한다 → 종결(이제 그 그룹에 WAITING·OPEN 이슈가 없다) → 시계를 옮겨 청구의 updated_at이 마지막 성공 대사의 시작보다 앞서게 한다 → 그 그룹의 새 행이 없는 FINAL 파일(변조로 지급 대상액이 실제로 다르게 준비) 적재 → 다른 영업일로 대사 → PAYOUT_GROSS_MISMATCH OPEN, PAYOUT_UNVERIFIED는 CLOSED 그대로. 닫힌 이슈 묶음 말고는 그 그룹이 수집될 길이 없음을 확인하려고, 같은 준비에서 종결 대신 이슈 행의 status를 SQL로 RESOLVED로 바꾼 대조 경우에는 PAYOUT_GROSS_MISMATCH가 생기지 않음을 함께 단언한다 */ }
// OpsSettlementCloseApiTest
@Test void closesIssueAndShowsClosureInIssueViews() { /* 200, GET /issues/{id}와 GET /issues?status=CLOSED에 closures 1건. 감사 로그 CLOSE_ISSUE */ }
@Test void issueCloseErrorCodes() { /* 409 ISSUE_NOT_OPEN, 404 ISSUE_NOT_FOUND·ADJUSTMENT_NOT_FOUND, 빈 사유·201자 사유·65자 adjustmentRef 400. 이모지 200자(코드 포인트) 사유는 200 */ }
@Test void closedIssueIsNotCountedAsUnresolvedInPayoutGroups() { /* C-16: 그룹의 입금 단계 이슈 하나를 종결 → unresolvedIssues가 하나 준다. 금액이 달라져 다시 열리면 하나 는다 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*ReconciliationIssueTest' --tests '*IssueCloseServiceTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 이름을 바꾼 리포지토리 메서드의 호출부를 모두 고친다(`grep -rn 'findOpenExcluding\|StatusNot' src`가 비어야 한다). 기존 테스트에서 "`RESOLVED`가 아님"으로 미해결을 가리는 판별식도 `isUnresolved()` 또는 `IN ('WAITING', 'OPEN')`으로 바꾼다. 확인한 곳은 `DepositReconcileTest`(209·726·845행 부근, `unresolved` 도우미 포함), `AcquisitionReconcileTest`(593행 부근), `OpsSettlementApiTest`(865행 부근)이고, `grep -rn "RESOLVED" src/test`로 남은 곳을 찾는다. 판별식만 바꾸고 기대 건수는 그대로 둔다(수동 종결이 없으면 결과가 같다).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS. 수동 종결이 없으면 대사의 평가 대상이 4b와 같으므로 기존 정산 테스트의 기대를 고치지 않았어야 한다.
- [ ] **Step 5: 커밋** — "이슈 수동 종결과 종결 기록, 닫힌 이슈의 재평가".

---

### Task 4: 회차·대상·준비 단계와 미완료 회차의 보호 (설계 §5.3 "배타"·"미완료 회차의 보호"·"선행 조건"·"준비 트랜잭션"·"그룹에 딸린 이슈", §6 C-1·C-3~C-10·C-14·C-15·F-6)

**Files:**
- Create: `settlement/domain/SettlementRun.java`, `SettlementRunStatus.java`, `SettlementRunTarget.java`, `TargetKind.java`, `TargetDisposition.java`, `ExclusionReason.java`, `settlement/infrastructure/SettlementRunRepository.java`, `SettlementRunTargetRepository.java`, `GroupIssueReader.java`, `CloseCandidateReader.java`, `ClosePreconditionReader.java`, `settlement/application/SnapshotAmounts.java`, `CloseRules.java`, `CloseEvaluator.java`, `CloseEvaluation.java`, `ClosePreparer.java`, `SettlementCloseNotReadyException.java`, `SettlementCloseInProgressException.java`
- Modify: `settlement/domain/JobType.java`(`CLOSE_SETTLEMENT`), `SettlementJobRun.java`(`conflictsWith`), `settlement/application/SettlementJobRunner.java`, `SettlementHooks.java`, `settlement/infrastructure/SettlementAdjustmentRepository.java`(`findPending`), `ops/application/OpsSettlementService.java`(`runJob`)
- Test: `settlement/application/CloseRulesTest.java`, `SnapshotAmountsTest.java`, `ClosePreparerTest.java`, `settlement/infrastructure/GroupIssueReaderTest.java`(모두 신규), `settlement/application/SettlementJobRunnerTest.java`, `settlement/domain/SettlementRunTest.java`(신규)

**Interfaces:**
- Consumes: Task 1의 `FeePolicyReader.applicableOn`, `PayoutGroupFactsReader.detail(key, today, policy)`. Task 2의 `JobStartLock`, `FeePolicyReader.unreconciled()`. Task 3의 `IssueStatus.isUnresolved()`, `SettlementAdjustmentRepository`.
- Produces:
  - `SettlementRunStatus { PREPARED, CLOSED, ABORTED }`, `TargetKind { GROUP, ADJUSTMENT }`, `TargetDisposition { INCLUDED, EXCLUDED }`, `ExclusionReason { NO_PAYOUT, NOT_FINAL, NO_FEE_RULE, AMOUNT_OVERFLOW, OPEN_ISSUE, VERDICT_CHANGED }`(선언 순서가 판정 순서다).
  - `SettlementRun`: `static SettlementRun prepare(LocalDate businessDate, int revision, String policyVersion, String preparedBy, String reason, Instant now)`, `void close(String snapshotHash, int itemCount, Instant now)`, `void abort(String abortedBy, String reason, Instant now)`(둘 다 `PREPARED`가 아니면 `IllegalStateException`), 접근자. `prepared_marker`는 매핑하지 않는다.
  - `SettlementRunRepository`: `Optional<SettlementRun> findPrepared()`(`status = PREPARED`인 한 행), `@Lock(PESSIMISTIC_WRITE) Optional<SettlementRun> findForUpdateById(long id)`, `int maxRevision(LocalDate businessDate)`(없으면 0. `ABORTED`도 센다).
  - `SettlementRunTarget`: `static SettlementRunTarget group(long runId, PayoutGroupKey key, TargetDisposition disposition, ExclusionReason reason, int openIssueCount, int closedIssueCount)`, `static SettlementRunTarget adjustment(long runId, SettlementAdjustment adjustment)`(항상 `INCLUDED`), `void markProcessed()`, 접근자. `processed`는 처음에 거짓이다(제외 대상은 끝까지 거짓).
  - `SettlementRunTargetRepository`: `List<SettlementRunTarget> findByRunIdOrderById(long runId)`, `long countByRunIdAndDispositionAndProcessed(long runId, TargetDisposition disposition, boolean processed)`. (청크용 조회는 Task 5가 더한다.)
  - `SettlementAdjustmentRepository.findPending() -> List<SettlementAdjustment>`: `settlement_item.adjustment_id`가 그 조정을 가리키는 항목이 없는 조정. `adjustment_ref`의 바이트 순.
  - `SnapshotAmounts`(순수): `record SnapshotAmounts(Long purchaseSum, Long refundSum, Long ourNet, Long ourFee, Long payoutGross, Long expectedDeposit)`, `static SnapshotAmounts of(PayoutGroupFacts facts, List<PayoutGroupDetail.Member> members)`. `purchaseSum`·`refundSum`은 `counted`인 구성 거래의 `requestAmount`를 종류별로 전부 더한 값이고 `long`을 넘으면 null. 나머지는 `DepositRules.amounts(facts)`의 값이다. `boolean complete()`는 `purchaseSum`·`refundSum`·`ourNet`·`payoutGross`가 모두 null이 아닌지다.
  - `CloseRules`(순수):
    - `record AttachedIssue(long id, IssueStage stage, String sourceRef, IssueType type, IssueStatus status, Long expectedAmount, Long actualAmount)`.
    - `record Decision(TargetDisposition disposition, ExclusionReason reason, List<Long> openIssueIds, int closedIssueCount)`. `openIssueIds`는 미해결(`WAITING`·`OPEN`)인 딸린 이슈의 ID(오름차순), `closedIssueCount`는 `CLOSED`인 딸린 이슈 수다. 제외든 포함이든 둘 다 채운다.
    - `static Decision decide(PayoutGroupFacts facts, List<PayoutGroupDetail.Member> members, List<AttachedIssue> attached)`. 순서대로 처음 맞는 사유로 제외한다: ① `facts.payout() == null` → `NO_PAYOUT` ② `!facts.finalLoaded()` → `NOT_FINAL` ③ `facts.feeRate() == null` → `NO_FEE_RULE` ④ `!SnapshotAmounts.of(facts, members).complete()` → `AMOUNT_OVERFLOW` ⑤ 미해결 딸린 이슈가 하나라도 있음 → `OPEN_ISSUE` ⑥ 재확인: `DepositRules.judgeGroup(facts)`의 결과 가운데 유형이 `PAYOUT_MISSING`·`PAYOUT_UNVERIFIED`·`PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`·`NEGATIVE_PAYOUT`·`PAYOUT_HELD`이고 `Raise`인 것마다, `attached`에 `stage = DEPOSIT`이고 `sourceRef`가 그 그룹의 `PAYOUT` 참조이며 유형이 같은 `CLOSED` 이슈가 있고 그 예상·실제 금액이 판정과 같아야 한다(`Objects.equals`). 하나라도 아니면 `VERDICT_CHANGED`. 모두 통과하면 `INCLUDED`.
  - `GroupIssueReader.attachedTo(PayoutGroupKey key, PayoutGroupDetail detail) -> List<CloseRules.AttachedIssue>`(상태를 가리지 않고 전부, ID 순, 중복 없음). 네 묶음(설계 5.3의 표):
    1. 지급: `stage = DEPOSIT`, `source_ref = SourceRef.of("PAYOUT", provider, groupId)`, 유형이 위 여섯.
    2. 매입: 구성 거래마다, `entryId`가 있으면 `stage = ACQUISITION`·`source_ref = SourceRef.of("ENTRY", entryId)`의 이슈 전부, 없으면 `SourceRef.of("ACQREC", provider, externalAcquisitionId)`의 이슈 전부.
    3. 승인: `entryId`가 있는 구성 거래마다, 그 원장의 승인 키(`ReconcileTargetReader.findAuthKeys`와 같은 대응: `payment_entry.action`이 `AUTHORIZE`면 `AUTH`, `CANCEL`이면 `CANCEL`, 그 시도의 `provider`·`merchant_request_id`)로 만든 `stage = AUTHORIZATION`·`source_ref = SourceRef.of(kind, provider, merchantRequestId)`의 이슈 전부.
    4. 원천 상충: 유형이 `SOURCE_CONFLICT`이고 `source_ref`가 아래 접두로 시작하는 이슈. 접두는 `SourceRef.of(...) + ":"`이고 비교는 `LEFT(source_ref, CHAR_LENGTH(?)) = ?`다(`LIKE`는 접두 안의 `%`·`_` 때문에 쓰지 않는다). 지급 예정 행 `SourceRef.of("SRC", "PAYOUTS", provider, groupId)`, 구성 거래의 매입 결과 행 `SourceRef.of("SRC", "ACQUISITIONS", provider, externalAcquisitionId)`, 구성 거래 원장의 승인 키와 `provider`·`kind`·`merchant_request_id`가 같은 `LOADED` 거래 내역 행마다 `SourceRef.of("SRC", "TRANSACTIONS", provider, kind, extTxId)`.
  - `CloseCandidateReader.candidates(LocalDate businessDate) -> List<PayoutGroupKey>`: (가) `LOADED` 파일의 `payout_record.business_date = D`인 그룹, (나) `LOADED` 파일의 `ACQUIRED`·`payout_group_id IS NOT NULL`·`business_date = D`인 매입 결과가 가리키는 그룹 가운데 `LOADED` 지급 예정이 없는 것. 둘을 합쳐 `settlement_item`의 그룹 항목(`kind = 'GROUP'`, 회차 상태 무관)에 있는 그룹을 뺀다. (`provider`, `payout_group_id`)의 바이트 순.
  - `ClosePreconditionReader`: `enum Unmet { NO_RECONCILE_OF_DATE, JOB_AFTER_RECONCILE, UNRECONCILED_FILE, UNRECONCILED_POLICY }`, `Set<Unmet> unmet(LocalDate businessDate)`. ① `job_type = 'RECONCILE'`·`status = 'SUCCEEDED'`·`business_date = D`인 실행이 없음 ② 성공한 `RECONCILE` 실행의 가장 큰 `id`보다 `id`가 큰 `SUBMIT_ACQUISITION`·`IMPORT_*` 실행이 있음(상태 무관. 성공한 대사가 없으면 ①로만 잡는다) ③ `files.findLoadedUnreconciled()`가 비어 있지 않음 ④ `feePolicies.unreconciled()`가 비어 있지 않음.
  - `CloseEvaluation`: `record CloseEvaluation(LocalDate businessDate, Set<Unmet> unmet, String policyVersion, List<Candidate> candidates, List<SettlementAdjustment> pendingAdjustments)`, `record Candidate(PayoutGroupKey key, CloseRules.Decision decision)`. `boolean nothingToClose()`(포함된 후보도 대기 조정도 없음).
  - `CloseEvaluator.evaluate(LocalDate businessDate) -> CloseEvaluation`(`@Transactional(readOnly = true)`. 호출자의 트랜잭션이 있으면 참여한다): 정책은 `feePolicies.applicableOn(D)`, 후보마다 `payoutGroupFacts.detail(key, calendar.today(clock), policy)`와 `GroupIssueReader`로 `CloseRules.decide`. 아무것도 쓰지 않는다. Task 8의 후보 조회가 같은 것을 부른다.
  - `ClosePreparer.prepare(RunContext run, LocalDate businessDate) -> Prepared`(`@Transactional(isolation = READ_COMMITTED)`): `JobStartLock.acquire()` → `guard.requireOwned(run)` → `evaluate` → `unmet`이 있으면 `SettlementCloseNotReadyException(unmet)` → `nothingToClose()`면 아무것도 넣지 않고 `Prepared(null, evaluation)` → 아니면 `SettlementRun.prepare(D, maxRevision(D) + 1, policyVersion, run.request().triggeredBy(), run.request().reason(), now)`와 대상 행(후보 전부와 대기 조정 전부)을 넣고, 실행 요약에 `settlementRunId`·`revision`·`candidates`·`included`·`excluded`·`adjustments`를 더해 `guard.saveProgress(run)`으로 같은 트랜잭션에 저장하고, `hooks.beforeClosePrepareCommit(businessDate)`를 부른 뒤 `Prepared(runId, evaluation)`. 회차를 만들지 않을 때는 `candidates`·`included`(0)·`excluded`·`adjustments`(0)만 더한다. `record Prepared(Long settlementRunId, CloseEvaluation evaluation)`.
  - `SettlementHooks.beforeClosePrepareCommit(LocalDate businessDate)`(no-op. 준비 트랜잭션이 커밋되기 직전).
  - `SettlementJobRun.conflictsWith`: 둘 중 하나가 `RECONCILE`이거나 `CLOSE_SETTLEMENT`면 배타다.
  - `OpsSettlementService.runJob`(`ops/application/OpsSettlementService.java`도 이 Task의 수정 대상이다): `JobType`에 `CLOSE_SETTLEMENT`가 생기면 지금 코드는 그것을 내려받기 적재로 보내 500이 난다. Task 6이 연결하기 전까지 `IMPORT_DEPOSITS`처럼 400으로 거른다.
  - `SettlementJobRunner.start`: 배타 검사 뒤에 `settlementRuns.findPrepared()`가 있으면, 요청이 `CLOSE_SETTLEMENT`가 아니거나 그 회차의 영업일이 요청의 영업일과 다를 때 `SettlementCloseInProgressException(settlementRunId, businessDate)`를 던진다. 시작 트랜잭션이 롤백되므로 실행 행도 만료 실행의 중단 처리도 남지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
// SettlementRunTest
@Test void preparedRunClosesOrAbortsOnlyOnce() { /* CLOSED·ABORTED에서 close·abort는 IllegalStateException */ }
// SnapshotAmountsTest
@Test void pdfExampleSums() { /* PURCHASE 100,000·110,000 → purchaseSum 210,000, refundSum 0, ourNet 210,000, ourFee 3,150 */ }
@Test void uncountedMembersAreNotSummed() {}
@Test void kindSumOverflowIsNullEvenWhenNetFits() { /* C-14: PURCHASE Long.MAX_VALUE 둘과 REFUND Long.MAX_VALUE 둘 → purchaseSum null, ourNet 0, complete() 거짓 */ }
// CloseRulesTest — PayoutGroupFacts와 Member를 직접 만든다
@Test void cleanGroupIsIncluded() {}
@Test void missingPayoutIsExcludedBeforeEverythingElse() { /* 이슈가 OPEN이어도 NO_PAYOUT */ }
@Test void partialOnlyIsNotFinalEvenWhenItsIssueIsClosed() { /* C-5 */ }
@Test void missingRateIsNoFeeRule() { /* C-9 */ }
@Test void amountOverflowIsExcluded() { /* C-14 */ }
@Test void waitingOrOpenAttachedIssueIsOpenIssueWithItsIds() { /* 매입·승인 단계 이슈, SOURCE_CONFLICT 포함. openIssueIds 오름차순 */ }
@Test void resolvedAndClosedAttachedIssuesDoNotExclude() { /* closedIssueCount는 CLOSED 수 */ }
@Test void raisedVerdictWithoutStoredIssueIsVerdictChanged() { /* C-15: FEE_MISMATCH가 발견인데 이슈가 없다 */ }
@Test void raisedVerdictWithResolvedIssueIsVerdictChanged() {}
@Test void raisedVerdictWithClosedIssueOfDifferentAmountsIsVerdictChanged() {}
@Test void raisedVerdictWithClosedIssueOfSameAmountsIsIncluded() { /* C-2·C-8의 규칙: PAYOUT_GROSS_MISMATCH, PAYOUT_HELD */ }
@Test void depositLayerVerdictsAreNotRechecked() { /* NOT_DEPOSITED가 발견이어도 포함(C-7) */ }
// GroupIssueReaderTest
@Test void collectsPayoutAcquisitionAuthorizationAndConflictIssuesOfTheGroup() { /* 네 묶음에서 하나씩 */ }
@Test void ignoresDepositLayerFileArrivalAndOtherGroupsIssues() { /* NOT_DEPOSITED, UNMATCHED_DEPOSIT, SOURCE_FILE_MISSING, ORPHAN_POINT_RESERVATION, 다른 그룹의 이슈 */ }
@Test void orphanResultUsesItsAcqrecUnit() {}
@Test void conflictPrefixDoesNotMatchLongerGroupId() { /* 그룹 "G1"의 접두가 "G10"의 상충을 잡지 않는다. ID에 '%'·'_'가 있어도 */ }
// ClosePreparerTest — runner.run(new JobRequest(CLOSE_SETTLEMENT, D, "*", ...), run -> preparer.prepare(run, D))로 부른다
@Test void preparesRunWithIncludedAndExcludedTargets() { /* C-1의 모양: A 포함, B는 EXCLUDED·OPEN_ISSUE·open_issue_count 1. 회차 PREPARED, revision 1, policy_version "1", 실행자·사유. 준비 뒤 본문이 예외로 끝나도(실행 FAILED) settlement_job_run.summary에 settlementRunId·revision 1·candidates 2·included 1·excluded 1·adjustments 0 */ }
@Test void nothingToCloseCreatesNoRun() { /* 후보가 모두 제외이고 대기 조정이 없다 → settlement_run 0건, Prepared.settlementRunId null */ }
@Test void groupWithoutPayoutIsRecordedAsNoPayout() { /* C-6: 다른 그룹이 포함될 때 대상에 EXCLUDED·NO_PAYOUT으로 남는다 */ }
@Test void notDepositedGroupIsIncluded() { /* C-7 */ }
@Test void notReadyWithoutSucceededReconcileOfThatDate() { /* C-10 */ }
@Test void notReadyWhenSubmitOrImportStartedAfterLastReconcile() { /* C-10: 실패한 IMPORT 실행도 */ }
@Test void notReadyWithUnreconciledFileOrPolicy() {}
@Test void jobsOfSameInstantAreOrderedByRunId() { /* F-6: 시계를 멈춘 채 ①~⑤ 뒤에는 준비되고, ⑤ 뒤 ② 뒤에는 SettlementCloseNotReadyException */ }
@Test void groupWhoseStoredIssuesMissNewVerdictIsVerdictChanged() { /* C-15: 대사를 건너뛴 상태를 만든다. 열린 이슈가 없는 그룹에서 버전 2(0.020000, effectiveFrom = D)를 TestFeePolicies로 넣고 markAllReconciled → 준비하면 그 그룹은 EXCLUDED·VERDICT_CHANGED */ }
@Test void failureBeforePrepareCommitLeavesNothing() { /* T10-g: hooks.beforeClosePrepareCommit이 예외 → 회차·대상 0건 */ }
// SettlementJobRunnerTest
@Test void closeSettlementExcludesAndIsExcludedByEverything() {}
@Test void preparedRunBlocksSubmitImportAndReconcile() { /* SettlementCloseInProgressException, settlement_job_run 행 수 그대로 */ }
@Test void preparedRunAllowsCloseOfItsDateOnly() { /* 같은 영업일은 시작, 다른 영업일은 SettlementCloseInProgressException */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CloseRulesTest' --tests '*ClosePreparerTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "마감 회차의 준비 단계와 포함·제외 판정, 미완료 회차의 작업 차단".

---

### Task 5: 청크 — 항목과 구성 거래 행 (설계 §5.3 "청크", §5.4, §5.10)

**Files:**
- Create: `settlement/domain/SettlementItem.java`, `SettlementItemLine.java`, `settlement/infrastructure/SettlementItemRepository.java`, `SettlementItemLineRepository.java`, `settlement/application/CloseChunkWriter.java`
- Modify: `settlement/application/SettlementProperties.java`(`Close`), `SettlementHooks.java`, `settlement/infrastructure/SettlementRunTargetRepository.java`, `src/main/resources/application.yml`
- Test: `settlement/application/CloseChunkWriterTest.java`(신규), `SettlementPropertiesTest.java`, `settlement/domain/InsertOnlyEntitiesTest.java`

**Interfaces:**
- Consumes: Task 4의 `SettlementRun`, `SettlementRunTarget`, `SnapshotAmounts`, `ClosePreparer`. Task 3의 `SettlementAdjustment`.
- Produces:
  - `SettlementProperties`에 맨 끝 구성 요소 `@DefaultValue Close close`를 더한다. `record Close(@DefaultValue("20") int chunkSize)`, 1 미만이면 `IllegalArgumentException("settlement.close.chunk-size: 1 이상이어야 합니다")`. 정규 생성자에는 `@ConstructorBinding`을 붙이고, 기존 일곱 인자 생성자를 `new Close(20)`으로 위임하는 생성자로 남긴다(`SourceFileParserTest`가 일곱 인자로 만든다).
  - `SettlementItem`(삽입만): `static SettlementItem group(long runId, PayoutGroupKey key, PayoutGroupFacts.PayoutView payout, SnapshotAmounts amounts, String policyVersion, BigDecimal feeRate, int closedIssueCount, Instant now)`(`payout_net`·`payout_fee`는 지급 예정 행의 값, 나머지 금액은 `amounts`), `static SettlementItem adjustment(long runId, SettlementAdjustment adjustment, PayoutGroupKey targetGroup, String targetExternalAcquisitionId, Instant now)`, 접근자.
  - `SettlementItemLine`(삽입만): `static SettlementItemLine of(long itemId, PayoutGroupDetail.Member member)`(`exclusion`은 `member.exclusion()`의 이름이고 없으면 null), 접근자.
  - `SettlementItemRepository`: `List<SettlementItem> findByRunIdOrderById(long runId)`, `Optional<SettlementItem> findClosedGroupItem(String provider, String payoutGroupId)`(`kind = GROUP`이고 그 회차가 `CLOSED`인 것. `PREPARED` 회차의 항목은 돌려주지 않는다), `Optional<SettlementItem> findByAdjustmentId(long adjustmentId)`. `SettlementItemLineRepository`: `List<SettlementItemLine> findByItemIdInOrderById(Collection<Long> itemIds)`, `Optional<SettlementItemLine> findByItemIdAndExternalAcquisitionId(long itemId, String externalAcquisitionId)`.
  - `SettlementRunTargetRepository.findNextUnprocessed(long runId, Pageable limit) -> List<SettlementRunTarget>`: `INCLUDED`이고 `processed`가 거짓인 대상. 그룹 대상이 먼저, 그 안에서 `source_ref`의 바이트 순.
  - `CloseChunkWriter.writeNext(RunContext run, long settlementRunId, int chunkIndex) -> int`(`@Transactional`. 처리한 대상 수, 남은 것이 없으면 0): `guard.requireOwned(run)` → 다음 `chunkSize`개 대상 → 대상마다 항목(그룹이면 행도)을 넣고 `markProcessed()` → `hooks.beforeCloseChunkCommit(settlementRunId, chunkIndex)`.
    - 그룹 대상: 정책은 `feePolicies.byVersion(회차의 policy_version)`, 값은 `payoutGroupFacts.detail(key, calendar.today(clock), policy)`와 `SnapshotAmounts.of`. 지급 예정이 없거나 `complete()`가 거짓이면 `IllegalStateException`(준비 단계가 걸렀으므로 입력이 바뀐 것이다). `closed_issue_count`는 대상 행의 값. 행은 `detail.members()` 전부다(순매입액에 들어가지 않은 것도).
    - 조정 대상: 조정의 대상 항목에서 그룹 키를, 대상 행(있으면)에서 `external_acquisition_id`를 읽어 옮긴다.
  - `SettlementHooks.beforeCloseChunkCommit(long settlementRunId, int chunkIndex)`(no-op. 청크 트랜잭션 안, 커밋 직전).

- [ ] **Step 1: 실패 테스트**

```java
// SettlementPropertiesTest
@Test void closeChunkSizeDefaultsTo20AndRejectsZero() {}
// InsertOnlyEntitiesTest — 대상에 SettlementItem, SettlementItemLine을 더한다
// CloseChunkWriterTest — @TestPropertySource(properties = "settlement.close.chunk-size=1"). 준비는 Task 4의 preparer로 한다
@Test void writesGroupItemWithPdfExampleValuesAndLines() { /* PDF 예시의 A 그룹: purchase_sum 210,000, refund_sum 0, our_net 210,000, policy_version "1", fee_rate 0.015000, our_fee 3,150, payout_net 206,850, payout_fee 3,150, payout_gross 210,000, expected_deposit 206,850, expected_date D+2, payout_status SCHEDULED, closed_issue_count 0. 행 2개(PURCHASE 100,000·110,000, counted, payment_entry_id·payment_id·request_amount 채움). 매입 전 취소로 상쇄된 30,000은 행이 아니다 */ }
@Test void oneChunkProcessesChunkSizeTargetsInByteOrder() { /* A·B 두 그룹, chunkSize 1 → 첫 호출 1(A), 둘째 1(B), 셋째 0 */ }
@Test void uncountedResultIsStillALineWithItsExclusion() { /* 대응 청구가 없는 ACQUIRED 결과를 그 그룹에 넣은 변조 파일 → 이슈를 종결해 포함시킨 뒤: counted 거짓, exclusion NO_REQUEST, request_amount·payment_entry_id NULL, request_id는 결과의 값 */ }
@Test void mismatchedGroupKeepsBothAmountsAsTheyAre() { /* 설계 5.4: PAYOUT_GROSS_MISMATCH를 종결한 그룹 → our_net과 payout_gross가 다른 채로, closed_issue_count 1 */ }
@Test void heldPayoutHasZeroExpectedDeposit() { /* C-8의 값 */ }
@Test void rolledBackChunkLeavesTargetUnprocessedAndNoItem() { /* hooks.beforeCloseChunkCommit이 예외 → 항목·행 0건, processed 거짓 */ }
@Test void adjustmentTargetsComeAfterGroupsAndCopyTheAdjustment() { /* 조정은 리포지토리로 직접 넣는다(CLOSED 회차의 항목을 대상으로). 항목: kind ADJUSTMENT, source_ref ADJ:{ref}, 대상 그룹 키, external_acquisition_id, amount, reason */ }
@Test void lostRunWritesNothing() { /* 실행 행을 ABANDONED로 바꾼 뒤 writeNext → RunLostException, 항목 0건 */ }
@Test void sameGroupCannotBecomeItemInTwoRuns() { /* 같은 source_ref의 항목을 다른 회차에 넣으면 uk_settlement_item_source_ref */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CloseChunkWriterTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. `application.yml`의 `settlement` 아래에 `close.chunk-size: 20`과 주석("마감 청크 트랜잭션 하나가 처리하는 대상 수")을 더한다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "마감 청크: 그룹·조정 항목과 구성 거래 행".

---

### Task 6: 해시·확정·재실행·포기와 마감된 그룹의 정책 고정 (설계 §5.3 "종료 트랜잭션"·"재실행"·"포기", §5.5 "그룹의 정책" 1·"마감의 고정", §5.7, §5.9 `jobs`·`abort`, §6 S-3·T10·T11-a·C-11)

**Files:**
- Create: `settlement/application/SnapshotHash.java`, `CloseFinisher.java`, `SettlementCloseAborter.java`, `SettlementCloseNotFoundException.java`, `SettlementCloseNotAbortableException.java`, `settlement/infrastructure/SnapshotReader.java`, `settlement/batch/CloseSettlementJob.java`, `ops/api/CloseAbortRequest.java`, `src/test/java/com/paymentlab/support/ExpectedSnapshot.java`
- Modify: `settlement/infrastructure/GroupPolicyResolver.java`, `settlement/application/SettlementHooks.java`, `ops/application/OpsSettlementService.java`(`runJob`), `OpsSettlementCloseService.java`, `OpsSettlementCloseTransaction.java`, `ops/api/OpsSettlementCloseController.java`, `OpsErrorHandler.java`, `OpsProblems.java`, `OpsErrorCode.java`, `OpsAuditLog.java`
- Test: `settlement/application/SnapshotHashTest.java`, `settlement/batch/CloseSettlementJobTest.java`(둘 다 신규), `ops/api/OpsSettlementCloseApiTest.java`

**Interfaces:**
- Consumes: Task 4의 `ClosePreparer`, `SettlementRunRepository`, Task 5의 `CloseChunkWriter`, 항목·행 리포지토리, Task 2의 `JobStartLock`.
- Produces:
  - `SnapshotHash`(순수, 정적):
    - `record Run(LocalDate businessDate, int revision, String policyVersion)`, `record Group(String provider, String payoutGroupId, LocalDate expectedDate, String payoutStatus, long purchaseSum, long refundSum, long ourNet, BigDecimal feeRate, long ourFee, long payoutNet, long payoutFee, long payoutGross, long expectedDeposit, int closedIssueCount, List<Line> lines)`, `record Line(String externalAcquisitionId, String requestId, String kind, long resultAmount, Long requestAmount, boolean counted, String exclusion)`, `record Adjustment(String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId, long amount, String reason)`.
    - `static String text(Run run, List<Group> groups, List<Adjustment> adjustments)`(Global Constraints의 형식. 입력 순서와 무관하게 정렬한다. 정렬은 UTF-8 바이트의 부호 없는 사전순이다), `static String sha256(String text)`, `static String of(Run, List<Group>, List<Adjustment>)`.
  - `SnapshotReader.read(long settlementRunId) -> Snapshot`(`record Snapshot(SnapshotHash.Run run, List<SnapshotHash.Group> groups, List<SnapshotHash.Adjustment> adjustments)`): 저장된 회차·항목·행에서 읽는다.
  - `CloseFinisher.finish(RunContext run, long settlementRunId)`(`@Transactional(propagation = MANDATORY)`. 실행기의 종료 트랜잭션 안에서 부른다): 회차를 잠가 읽고, `INCLUDED`인데 `processed`가 거짓인 대상이 있으면 `IllegalStateException`, `snapshot = snapshotReader.read(settlementRunId)`로 읽어 `SnapshotHash.of(snapshot.run(), snapshot.groups(), snapshot.adjustments())`와 항목 수로 `settlementRun.close(...)`. 실행 요약에 `lines`(그 회차의 구성 거래 행 수)를 더한다. 회차가 없는 성공은 `CloseSettlementJob`의 종료 콜백이 `lines`를 0으로 더한다.
  - `SettlementHooks`: `afterClosePrepared(long settlementRunId)`(준비 트랜잭션이 커밋된 직후. 새로 준비했을 때만), `afterCloseChunkCommitted(long settlementRunId, int chunkIndex)`(청크가 커밋된 직후).
  - `CloseSettlementJob.run(LocalDate businessDate, String triggeredBy, String reason) -> JobRunSummary`: `JobRequest(CLOSE_SETTLEMENT, businessDate, "*", ...)`로 `runner.run`. 본문: `settlementRuns.findPrepared()`가 있으면(시작 트랜잭션이 영업일이 같음을 보장했다) 그 회차를 이어 가고, 없으면 `preparer.prepare` → `afterClosePrepared`. 회차가 있으면 `writeNext`가 0을 돌려줄 때까지 청크를 돌리며 청크마다 `afterCloseChunkCommitted`를 부른다. 종료 콜백에서 회차가 있으면 `finisher.finish`.
    - 요약 키: `candidates`·`included`·`excluded`·`adjustments`는 항상, `settlementRunId`·`revision`은 회차가 있을 때만, `lines`는 성공한 실행이면 항상(회차가 없으면 0)이다. 새로 준비한 실행은 준비 트랜잭션이 회차와 함께 요약을 커밋한다(Task 4). 이어 가는 실행은 첫 청크 전에 한 트랜잭션에서 `guard.requireOwned` 뒤 같은 키를 대상 행에서 세어 더하고 `guard.saveProgress`로 저장한다. 그래서 준비 직후에 죽은 실행의 기록에도 회차 ID가 남는다.
  - `SettlementCloseAborter.abort(long settlementRunId, String reason, String operatorId) -> SettlementRun`(`@Transactional(isolation = READ_COMMITTED)`): `now = JobStartLock.acquireAndAbandonExpired()` → `isRunning(CLOSE_SETTLEMENT)`면 `SettlementJobRunningException` → 회차를 잠가 읽는다(없으면 `SettlementCloseNotFoundException`) → `PREPARED`가 아니면 `SettlementCloseNotAbortableException` → 그 회차의 행과 항목을 지운다(`SettlementItemLineRepository.deleteByRunId(long runId)`, `SettlementItemRepository.deleteByRunId(long runId)`. 둘 다 이 Task가 더하는 `@Modifying` 삭제 쿼리이고 호출하는 곳은 여기뿐이다. 행을 먼저 지운다. 대상 행은 남긴다) → `abort(...)`.
  - `GroupPolicyResolver.policyFor`: `SettlementItemRepository.findClosedGroupItem`으로 찾아, 그 그룹이 `CLOSED` 회차의 그룹 항목에 있으면 `new FeePolicy(item.policyVersion(), Map.of(key.provider(), item.feeRate()))`, 아니면 Task 1대로.
  - 운영 API:
    - `OpsSettlementService.runJob`: Task 4가 둔 400 거름을 없애고, `CLOSE_SETTLEMENT`면 `provider`가 null이 아니거나 영업일이 오늘 이후일 때 400, 아니면 `closeSettlementJob.run(date, operatorId, reason)`.
    - `POST /closes/{id}/abort` 본문 `CloseAbortRequest(String reason)` → 200, 응답 `{"id", "businessDate", "revision", "status": "ABORTED"}`. 404 `SETTLEMENT_CLOSE_NOT_FOUND`, 409 `SETTLEMENT_CLOSE_NOT_ABORTABLE`·`SETTLEMENT_JOB_RUNNING`.
    - `OpsErrorHandler`: `SettlementCloseInProgressException` → 409 `SETTLEMENT_CLOSE_IN_PROGRESS`, `SettlementCloseNotReadyException` → 409 `SETTLEMENT_CLOSE_NOT_READY`(본문 속성 `unmet`에 채우지 못한 조건의 이름 목록. 정해진 이름이라 요청 값이 섞이지 않는다). 이 둘은 `OpsSettlementController`에도 적용된다(기존 작업·업로드가 던진다).
  - `ExpectedSnapshot`(테스트 지원. 앱의 해시 코드를 부르지 않고 형식을 따로 구현한다): `static ExpectedSnapshot of(LocalDate businessDate, int revision, String policyVersion)`, `group(String provider, String payoutGroupId, LocalDate expectedDate, String payoutStatus, long purchaseSum, long refundSum, long ourNet, String feeRate, long ourFee, long payoutNet, long payoutFee, long payoutGross, long expectedDeposit, int closedIssueCount)`, `line(String externalAcquisitionId, String requestId, String kind, long resultAmount, Long requestAmount, boolean counted, String exclusion)`(직전 `group`에 붙는다), `adjustment(String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId, long amount, String reason)`, `String text()`, `String hash()`. `static void assertStoredHashesMatch(JdbcTemplate jdbc)`: `CLOSED` 회차마다 `settlement_item`·`settlement_item_line` 행을 SQL로 읽어 이 클래스로 다시 해시한 값이 `snapshot_hash`와 같은지 확인한다(설계 6장 "공통 검사").

- [ ] **Step 1: 실패 테스트**

```java
// SnapshotHashTest
@Test void goldenTextAndDigest() {
    // Run(2026-12-16, 1, "1"); Group A/A-PG-1, 2026-12-18, SCHEDULED, 210000, 0, 210000, 0.015, 3150, 206850, 3150, 210000, 206850, 0
    // Line(A-ACQ-1, ACQ-11, PURCHASE, 100000, 100000, true, null), Line(A-ACQ-2, ACQ-12, PURCHASE, 110000, 110000, true, null)
    // Adjustment(ADJ-1, A, A-PG-1, null, -100, "입금 차이 조정")
    assertThat(SnapshotHash.text(run, groups, adjustments)).isEqualTo("""
            PAYMENTLAB-SETTLEMENT-SNAPSHOT/1
            RUN|2026-12-16|1|1
            G|A|A-PG-1|2026-12-18|SCHEDULED|210000|0|210000|0.015000|3150|206850|3150|210000|206850|0
            L|A-ACQ-1|ACQ-11|PURCHASE|100000|100000|1|
            L|A-ACQ-2|ACQ-12|PURCHASE|110000|110000|1|
            A|ADJ-1|A|A-PG-1||-100|입금 차이 조정
            """);
    assertThat(SnapshotHash.of(run, groups, adjustments))
            .isEqualTo("bc35e49bd7d606b2bf7db0dd0b0bac5252e3a16e2088b51960fbab170130ea42");
}
@Test void emptyRunWithoutPolicyVersion() { /* Run(2026-12-16, 2, null), 항목 없음 → "…/1\nRUN|2026-12-16|2|\n", 772505bff3cf1c78cb583359a4b3dd46a25c2012b680818ee3669cf5d36c12ef */ }
@Test void orderDoesNotDependOnInputOrder() { /* 그룹·행·조정을 뒤섞어도 같은 텍스트 */ }
@Test void sortsByUnsignedUtf8BytesNotByLocaleOrUtf16() { /* "B" < "a", "Z" < "가", U+FF5E(BMP) < U+1F600(보충 평면: UTF-16 비교로는 뒤집힌다) */ }
@Test void groupOrderUsesProviderThenGroupId() {}
@Test void escapesBackslashPipeLfAndCr() { /* "a|b\\c\nd\re" → "a\\|b\\\\c\\nd\\re" */ }
@Test void nullValuesAreEmptyAndUncountedIsZero() { /* requestAmount null, exclusion "NO_REQUEST", counted false */ }
@Test void feeRateAlwaysHasSixDecimals() { /* 0.02 → 0.020000, 0 → 0.000000 */ }
@Test void longMinValueAmount() { /* Review Focus 3: A 줄에 -9223372036854775808 */ }
// CloseSettlementJobTest — @TestPropertySource(properties = "settlement.close.chunk-size=1"), 훅은 @MockitoSpyBean.
// 준비: A는 PDF 예시, B는 routePolicies.activate("test-b-only", List.of(Rule.of("*", "*", "B"))) 뒤 결제 한 건(끝나면 routePolicies.restoreSeed()). D+1에 ①~⑤.
@Test void closesBothProvidersAndStoresExpectedHash() { /* S-3: 1회차 CLOSED, 그룹 항목 2개, item_count 2. A 항목의 값(Task 5와 같다). 해시 = ExpectedSnapshot(그룹 ID·외부 매입 ID·요청 ID는 원천 테이블에서 읽는다).hash(). 요약에 settlementRunId·revision 1·candidates 2·included 2·excluded 0·adjustments 0·lines. 실행 SUCCEEDED */ }
@Test void resumeAfterFirstChunkGivesSameRunAndHash() { /* T10-a: afterCloseChunkCommitted(_, 0)에서 예외 → 실행 FAILED, 회차 PREPARED, 항목 1개. 다시 실행 → 같은 회차 ID가 CLOSED, 항목이 대상과 일대일, 해시 = S-3의 기대 해시 */ }
@Test void resumeAfterAbandonedRun() { /* T10-a: 훅에서 스레드를 멈춘 채 lease 경과 → 새 실행이 시작하며 이전 실행 ABANDONED, 같은 결과 */ }
@Test void resumeFromEveryInterruptionPoint() { /* T10-b: afterClosePrepared(항목 0개), 마지막 afterCloseChunkCommitted(확정 전), beforeCloseChunkCommit(롤백) 각각 → 같은 회차, 같은 해시 */ }
@Test void staleRunCannotWriteAfterNewRunClosed() { /* T10-d: 멈춰 있던 이전 실행을 풀면 다음 청크에서 RunLostException. 항목·행·해시 그대로 */ }
@Test void secondCloseWithNothingLeftCreatesNoRun() { /* T10-e: 실행은 SUCCEEDED, 요약은 정확히 candidates 0·included 0·excluded 0·adjustments 0·lines 0(settlementRunId·revision 키 없음), 회차는 1개 */ }
@Test void abortedRunReleasesJobsAndItsGroupsReturn() { /* T10-f: 중단 → abort → 회차 ABORTED, 그 회차의 항목·행 0건, 대상 행은 남음. SUBMIT_ACQUISITION이 실행된다. 대사 뒤 마감 → revision 2가 CLOSED, 그룹 2개 */ }
@Test void abortAbandonsExpiredRunAndRejectsLiveOne() { /* T10-f': lease가 남았으면 SettlementJobRunningException, 지나면 그 실행 ABANDONED·회차 ABORTED */ }
@Test void interruptionAtAdjustmentChunkDoesNotDuplicateIt() { /* T10-h: 조정은 리포지토리로 직접 넣는다. 조정 항목 1개, 대상 모두 processed, 해시 = 기대 해시 */ }
@Test void excludedGroupClosesInNextRevisionAfterManualClose() { /* C-1·C-2: B의 지급 예정을 변조 → 1회차는 A만. 이슈 종결 뒤 마감 → 2회차에 B(our_net ≠ payout_gross, closed_issue_count 1). 1회차의 항목·행·해시 그대로 */ }
@Test void groupWithOpenAcquisitionIssueIsExcluded() { /* C-3: A의 매입 결과 한 행의 금액을 변조해 ACQUISITION_AMOUNT_MISMATCH OPEN → 마감하면 A는 EXCLUDED·OPEN_ISSUE, B만 확정 */ }
@Test void groupWithOpenAuthorizationIssueIsExcluded() { /* C-4: A의 거래 내역 한 행의 금액을 변조해 승인 단계 AMOUNT_MISMATCH OPEN → A는 EXCLUDED·OPEN_ISSUE, B만 확정 */ }
@Test void finalWithoutRowsReopensVerificationAndExcludesGroup() { /* C-13의 끝: PAYOUT_UNVERIFIED를 종결한 그룹에 새 행 없는 FINAL이 오고 다른 영업일로 대사한 뒤 마감 → PAYOUT_GROSS_MISMATCH OPEN 때문에 EXCLUDED·OPEN_ISSUE(NOT_FINAL이 아니다) */ }
@Test void policyRegisteredDuringReconcileBlocksCloseUntilNextReconcile() { /* T11-b'': 위 ReconcileJobTest와 같은 방식(대사를 래치로 멈추고 다른 스레드에서 버전 2를 등록·커밋) → 대사 성공 뒤 마감은 SettlementCloseNotReadyException(UNRECONCILED_POLICY), 회차 0건. 다시 대사하면 reconciled_at이 채워지고 그룹에 버전 2의 FEE_MISMATCH OPEN이 생기며, 마감은 준비 조건을 통과해 그 그룹을 OPEN_ISSUE로 제외한다 */ }
@Test void closedGroupKeepsItsPolicyAfterRetroactiveRegistration() { /* T11-a: 마감 뒤 버전 2(0.020000, effectiveFrom = D) 등록 → 저장된 해시 = 다시 읽어 계산한 해시 = 등록 전 값. D+1 대사 뒤 A 그룹에 FEE_MISMATCH 없음. reader.detail(A)의 policyVersion "1", feeRate 0.015000. 버전 2의 reconciled_at이 채워진다 */ }
@Test void nextRevisionOfSameDateUsesVersionApplicableThen() { /* 설계 5.5 "마감의 고정": 1회차(버전 1) 뒤 소급 등록과 대사, 2회차의 policy_version은 "2" */ }
@Test void oddIdentifiersCloseAndHashMatchesExpectedText() { /* Review Focus 2: @ParameterizedTest. 지급 예정·매입 결과 파일의 그룹 ID를 "G|1:%x \\y"와, ':'와 '%'를 섞은 정확히 64자(코드 포인트)인 ID로 바꿔 업로드 → 마감되고(대상·항목의 source_ref가 인코딩으로 늘어나도 저장된다) 해시 = ExpectedSnapshot */ }
// 모든 테스트의 끝: ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate), LedgerSnapshot 불변
// OpsSettlementCloseApiTest
@Test void closeSettlementJobValidation() { /* C-11: 오늘·미래 영업일, provider를 보냄 → 400, settlement_job_run 0건 */ }
@Test void closeNotReadyAndInProgressCodes() { /* 대사 없이 → 409 SETTLEMENT_CLOSE_NOT_READY(unmet에 NO_RECONCILE_OF_DATE), 회차 0건. PREPARED 회차가 있을 때 SUBMIT·IMPORT·업로드·RECONCILE·다른 영업일의 CLOSE → 409 SETTLEMENT_CLOSE_IN_PROGRESS(T10-c) */ }
@Test void abortOfUnknownOrFinishedRunIsNotServerError() { /* Review Focus 5: 없는 ID 404, CLOSED·ABORTED 409 SETTLEMENT_CLOSE_NOT_ABORTABLE, 빈 사유 400. 회차·감사 로그 그대로. PREPARED는 200이고 감사 로그 ABORT_SETTLEMENT_CLOSE */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SnapshotHashTest' --tests '*CloseSettlementJobTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 준비 조건을 채우지 못한 마감은 실행 기록이 `FAILED`로 남는다(원천을 받지 못한 적재와 같다). 회차·대상·항목은 만들지 않는다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "마감 작업: 스냅샷 해시와 확정, 중단 후 재실행, 포기, 마감된 그룹의 정책 고정".

---

### Task 7: 조정 (설계 §5.8, §5.9 `adjustments`, §6 T11-c~g)

**Files:**
- Create: `settlement/application/AdjustmentService.java`, `SettlementItemNotFoundException.java`, `AdjustmentRefConflictException.java`, `ops/api/AdjustmentRequest.java`, `ops/application/AdjustmentView.java`
- Modify: `settlement/infrastructure/SettlementAdjustmentRepository.java`, `ops/application/OpsSettlementCloseService.java`, `OpsSettlementCloseTransaction.java`, `ops/api/OpsSettlementCloseController.java`, `OpsErrorHandler.java`, `OpsProblems.java`, `OpsErrorCode.java`, `OpsAuditLog.java`
- Test: `settlement/application/AdjustmentServiceTest.java`(신규), `settlement/batch/CloseSettlementJobTest.java`, `ops/api/OpsSettlementCloseApiTest.java`

**Interfaces:**
- Consumes: Task 3의 `SettlementAdjustment`, Task 5의 항목·행 리포지토리, Task 6의 `CloseSettlementJob`, Task 2의 `JobStartLock`.
- Produces:
  - `AdjustmentService`:
    - `record Command(String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId, long amount, String reason)`, `record Recorded(SettlementAdjustment adjustment, boolean created)`.
    - `@Transactional(isolation = READ_COMMITTED) Recorded record(Command command, String operatorId)`: `JobStartLock.acquire()` → 대상 항목은 `findClosedGroupItem`으로 찾은 `CLOSED` 회차의 그 그룹 항목(없으면 `SettlementItemNotFoundException`) → `externalAcquisitionId`가 있으면 그 항목의 행(없으면 `SettlementItemNotFoundException`) → 같은 `adjustmentRef`가 있으면 대상 항목·대상 행·금액·사유가 모두 같을 때 `created = false`, 다르면 `AdjustmentRefConflictException` → 없으면 저장하고 `created = true`. 실행자는 비교하지 않는다.
  - `SettlementAdjustmentRepository`: `Page<SettlementAdjustment> findByTargetItemIdOrderByIdDesc(long targetItemId, Pageable pageable)`, `Page<SettlementAdjustment> findAllByOrderByIdDesc(Pageable pageable)`.
  - 운영 API:
    - `POST /adjustments` 본문 `AdjustmentRequest(String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId, Long amount, String reason)` → 새 조정 201, 같은 내용 200. 응답 `AdjustmentView`.
    - 검증(400): `adjustmentRef` 1\~64자(공백뿐이면 안 됨), `provider`는 설정된 결제사, `payoutGroupId` 1\~64자, `externalAcquisitionId`는 생략하거나 1\~64자, `amount`는 `long` 범위의 정수이고 0이 아님(없음·0은 서비스가 400으로 거른다. 소수와 범위 밖은 `Long` 바인딩이 실패해 기존 처리기가 400을 낸다. `PointEarnRequest.amount`와 같은 동작이다), 사유.
    - 404 `SETTLEMENT_ITEM_NOT_FOUND`, 409 `ADJUSTMENT_REF_CONFLICT`.
    - `GET /adjustments?provider=&payoutGroupId=&page=&size=`(두 조건은 함께 보내거나 함께 생략한다. 하나만 보내면 400) → `{"items", "page", "size", "total"}`. 그 그룹이 마감되지 않았으면 빈 목록이다.
    - `AdjustmentView(long id, String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId, long amount, String reason, String createdBy, Instant createdAt, IncludedIn includedIn)`, `IncludedIn(long settlementRunId, LocalDate businessDate, int revision, String status)`. `SettlementItemRepository.findByAdjustmentId`로 찾은 조정 항목이 없으면 `includedIn`은 null(대기 중)이다.

- [ ] **Step 1: 실패 테스트**

```java
// AdjustmentServiceTest — 준비: S-3까지 마감한 상태
@Test void recordsAdjustmentForClosedGroup() {}
@Test void recordsAdjustmentForMemberLine() {}
@Test void replayWithSameContentReturnsExisting() { /* T11-e: created = false, 1건 */ }
@Test void sameRefWithDifferentAmountReasonOrTargetConflicts() { /* T11-e */ }
@Test void unclosedGroupOrUnknownLineIsNotFound() { /* T11-f: 마감되지 않은 그룹, PREPARED 회차에만 있는 그룹, 없는 원거래 */ }
@Test void closingIssueWithAdjustmentLinksIt() { /* Task 3에서 미룬 경로: issue_closure.adjustment_id */ }
// CloseSettlementJobTest
@Test void pendingAdjustmentEntersNextRunOfAnyDateOnce() { /* T11-g: 조정을 기록하고 CLOSE(D) → 2회차에 조정 항목만 1개, policy_version은 D에 적용되는 버전. 한 번 더 → 회차가 생기지 않는다 */ }
@Test void adjustmentRecordedAfterPrepareWaitsForNextRun() { /* 중단된 PREPARED 회차가 있는 동안 조정을 기록(막히지 않는다) → 그 회차를 이어 확정해도 조정 항목이 없다. 다음 마감에 들어간다 */ }
@Test void adjustmentDoesNotChangeTargetItemOrItsRunHash() { /* T11-c의 불변 부분: 1회차의 항목·행·해시가 조정 전과 같다 */ }
@Test void depositShortIsClosedByAdjustmentAndStaysClosed() { /* T11-c: D+2에 206,750 입금, D+3 대사로 DEPOSIT_SHORT OPEN → 조정(−100) → 그 조정으로 종결 → 다시 대사해도 CLOSED. T11-d: 50원 더 입금 뒤 대사 → OPEN(실제 206,800, 차이 −50), 종결 기록은 남는다 */ }
// OpsSettlementCloseApiTest
@Test void recordsAdjustmentAndListsItWithItsRun() { /* 201 → 목록에 includedIn null → 마감 뒤 includedIn에 회차. 감사 로그 RECORD_ADJUSTMENT 1건 */ }
@Test void adjustmentReplayIs200AndChangedIs409() { /* 재전송은 감사 로그를 더 남기지 않는다 */ }
@Test void concurrentSameRefAdjustmentsCreateOne() { /* Review Focus 1: 두 스레드가 CountDownLatch로 맞춰 같은 본문을 POST → 응답 상태가 201 하나와 200 하나, settlement_adjustment 1건, RECORD_ADJUSTMENT 감사 로그 1건 */ }
@Test void rejectsMalformedAmountsAndAcceptsLongMin() { /* Review Focus 3: 0, 1.5, 9223372036854775808, 없음 → 400, 조정 0건. -9223372036854775808 → 201 */ }
@Test void adjustmentValidationAndNotFound() { /* 빈 ref, 65자 ref, 설정에 없는 provider, 빈 사유 → 400. 마감되지 않은 그룹 404 SETTLEMENT_ITEM_NOT_FOUND. provider만 보낸 목록 조회 400 */ }
@Test void adjustmentRefAndReasonWithOddCharactersRoundTrip() { /* Review Focus 2: ref "ADJ:1|x", 사유에 줄바꿈과 이모지 → 201, 조회가 같은 값. 마감 뒤 ExpectedSnapshot.assertStoredHashesMatch */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*AdjustmentServiceTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 동시 요청은 작업 시작 잠금으로 직렬화되므로 유일 키 위반을 다시 시도하는 코드는 두지 않는다.
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "조정 기록과 후속 마감 반영".

---

### Task 8: 마감 조회 API (설계 §5.9 `closes`·`candidates`·`payout-groups/detail`, §6 C-12·C-12')

**Files:**
- Create: `ops/application/SettlementCloseView.java`, `SettlementCloseItemView.java`, `CloseCandidatesView.java`
- Modify: `ops/application/OpsSettlementCloseService.java`, `ops/api/OpsSettlementCloseController.java`, `ops/application/OpsSettlementService.java`(`payoutGroup`), `PayoutGroupView.java`, `settlement/infrastructure/SettlementRunRepository.java`(`search`), `SettlementItemRepository.java`
- Test: `ops/api/OpsSettlementCloseApiTest.java`

**Interfaces:**
- Consumes: Task 4의 `CloseEvaluator`, 회차·대상 리포지토리, Task 5의 항목·행 리포지토리, Task 7의 조정 리포지토리.
- Produces(모두 읽기 전용이고 아무것도 쓰지 않는다):
  - `SettlementRunRepository.search(LocalDate businessDate, SettlementRunStatus status, Pageable) -> Page<SettlementRun>`(null인 조건은 적용하지 않는다. `id` 내림차순). `SettlementItemRepository.findByRunIdOrderById(long runId, Pageable) -> Page<SettlementItem>`.
  - `GET /closes?businessDate=&status=&page=&size=` → `{"items": [SettlementCloseView.Summary], "page", "size", "total"}`. `Summary(long id, LocalDate businessDate, int revision, String status, String policyVersion, String snapshotHash, int itemCount, String preparedBy, String prepareReason, Instant preparedAt, Instant closedAt, String abortedBy, String abortReason, Instant abortedAt)`.
  - `GET /closes/{id}` → `SettlementCloseView(Summary run, List<Target> targets)`. `Target(String kind, String sourceRef, String provider, String payoutGroupId, String disposition, String exclusionReason, int openIssueCount, int closedIssueCount, boolean processed)`. 404 `SETTLEMENT_CLOSE_NOT_FOUND`.
  - `GET /closes/{id}/items?page=&size=` → `{"items": [SettlementCloseItemView], "page", "size", "total"}`. `SettlementCloseItemView`는 `settlement_item`의 값이다(행은 싣지 않는다. 종류에 해당하지 않는 값은 null). 404.
  - `GET /closes/items/detail?provider=&payoutGroupId=` → `{"run": Summary, "item": SettlementCloseItemView, "lines": [Line], "adjustments": [AdjustmentView]}`. `CLOSED` 회차의 그룹 항목만 대상이다. `Line`은 `settlement_item_line`의 값. 검증은 `GET /payout-groups/detail`과 같다(설정된 결제사, 1~64자). 없으면 404 `SETTLEMENT_ITEM_NOT_FOUND`.
  - `GET /closes/candidates?businessDate=` → `CloseCandidatesView(LocalDate businessDate, PreparedRun preparedRun, List<String> unmet, String policyVersion, List<Candidate> candidates, int pendingAdjustments)`. 영업일이 오늘 이후면 400.
    - 서비스 메서드 전체가 `@Transactional(readOnly = true)` 하나다(기본 격리 수준 `REPEATABLE READ`). `findPrepared()`와 `evaluate()`가 같은 일관된 읽기를 써야, 둘 사이에 다른 요청이 회차를 준비하고 청크를 쓰더라도 "`preparedRun`은 null인데 후보가 일부 빠진" 응답이 나오지 않는다. 트랜잭션의 첫 읽기가 `findPrepared()`다.
    - `PREPARED` 회차가 있으면 `preparedRun = PreparedRun(long id, LocalDate businessDate, int revision)`이고 `unmet`·`candidates`는 빈 목록, `policyVersion`은 null, `pendingAdjustments`는 0이다(평가하지 않는다).
    - 없으면 `preparedRun`은 null이고 `CloseEvaluator.evaluate`의 결과다. `Candidate(String provider, String payoutGroupId, boolean included, String exclusionReason, List<Long> openIssueIds, int closedIssueCount)`.
  - `PayoutGroupView`에 맨 끝 필드 `Close close`를 더한다. `Close(long settlementRunId, LocalDate businessDate, int revision)`, `CLOSED` 회차의 그룹 항목이 없으면 null이다. `policyVersion`·`feeRate`는 Task 6의 `GroupPolicyResolver`가 이미 고정한 값을 준다.
  - 경로의 `{id}`는 `long`으로 받는다. 숫자가 아니면 기존 처리기가 400을 낸다. 0 이하는 404다.

- [ ] **Step 1: 실패 테스트**

```java
// OpsSettlementCloseApiTest
@Test void listsAndShowsCloseWithTargets() { /* C-1의 상태: GET /closes?businessDate=D에 1회차(해시, itemCount 1), GET /closes/{id}의 targets에 A INCLUDED·processed, B EXCLUDED·OPEN_ISSUE·openIssueCount 1 */ }
@Test void closeItemsAndGroupDetail() { /* /closes/{id}/items에 그룹 항목, /closes/items/detail에 항목·행 2개·조정 목록. 조정을 기록하면 adjustments에 나온다 */ }
@Test void candidatesMatchWhatPrepareDoes() { /* C-12: 조회 결과의 포함 여부·제외 사유·이슈 수(openIssueIds의 크기, closedIssueCount)가 이어서 실행한 마감의 대상 행과 같다. openIssueIds는 준비해 둔 이슈의 실제 ID와 같다. 조회 전후로 settlement 테이블의 행 수가 같다 */ }
@Test void candidatesReportUnmetPreconditions() { /* 대사 뒤 업로드 → unmet에 JOB_AFTER_RECONCILE·UNRECONCILED_FILE */ }
@Test void candidatesWithPreparedRunReturnOnlyThatRun() { /* C-12': 중단으로 PREPARED인 동안 정책 버전과 조정을 더 등록하고 조회 → preparedRun만, candidates 빈 목록. 이어서 마감 → 준비 때의 대상과 정책으로 확정(해시 = S-3의 기대 해시), 새 조정은 대기 중 */ }
@Test void candidatesAreConsistentWhenAPrepareCommitsMidway() { /* 후보 조회가 findPrepared()를 읽은 직후(SettlementRunRepository 스파이로 멈춘다) 다른 스레드에서 마감을 준비하고 첫 청크까지 커밋한 뒤 조회를 푼다 → 응답은 preparedRun null과 후보 2개(조회가 시작한 시점의 모습)이거나, preparedRun만이다. preparedRun이 null인데 후보가 1개인 응답은 나오지 않는다 */ }
@Test void closeLookupsWithBadIdsAreClientErrors() { /* Review Focus 5: /closes/0·/closes/999999 → 404, /closes/abc → 400, /closes/items/detail의 없는 그룹·PREPARED 회차에만 있는 그룹 → 404 SETTLEMENT_ITEM_NOT_FOUND, 빈·65자 그룹 ID·설정에 없는 결제사 → 400, candidates의 미래 영업일 400, size 101 400 */ }
@Test void itemDetailAcceptsOddGroupIds() { /* Review Focus 2: @ParameterizedTest. "G|1:%x \\y"와 ':'·'%'를 섞은 64자 ID로 마감한 그룹을 질의 파라미터로 조회 */ }
@Test void payoutGroupDetailShowsCloseAndPinnedPolicy() { /* 마감 전 close null. 마감하고 버전 2를 소급 등록한 뒤 close에 회차, policyVersion "1", feeRate 0.015000 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*OpsSettlementCloseApiTest'` → FAIL(404·컴파일 실패).
- [ ] **Step 3: 구현** — 위 Interfaces. 페이지 검증은 `OpsSettlementController.requirePage`와 같은 규칙을 쓴다(공용으로 옮겨도 된다).
- [ ] **Step 4: 통과 확인** — `./gradlew --offline :test` 전체 PASS.
- [ ] **Step 5: 커밋** — "마감 회차·항목·후보 조회 API".

---

### Task 9: 인수 테스트와 문서 (설계 §6, §8)

**Files:**
- Modify: `src/test/java/com/paymentlab/acceptance/SettlementAcceptanceTest.java`(클래스에 `@TestPropertySource(properties = "settlement.close.chunk-size=1")`과 `@MockitoSpyBean SettlementHooks hooks`를 더한다. 청크 크기는 결과를 바꾸지 않는다), `docs/spec/decisions.md`, `README.md`

**Interfaces:**
- Consumes: 앞의 모든 Task. 정산 작업과 명령은 운영 API로만 실행하고 결과는 DB 행과 조회 API로 확인한다.
- Produces(인수 테스트 도우미):
  - `close(LocalDate businessDate)`(⑥. `runJob("CLOSE_SETTLEMENT", date, null)`), `postClose(LocalDate)`(상태를 단언하지 않는 `ResultActions`).
  - `payOnB(String orderRef, long amount)`(라우팅 정책을 B 전용으로 바꿔 결제하고 시드로 되돌린다).
  - `registerPolicy(String version, LocalDate effectiveFrom, String rateOfA, String rateOfB)`, `recordAdjustment(String ref, String provider, String groupId, long amount)`, `closeIssue(long issueId, String adjustmentRef)`, `issueId(String issueType, String sourceRef)`.
  - `Map<String, Object> runRow(LocalDate businessDate, int revision)`, `assertRunUnchanged(Map<String, Object> runRowBefore)`(그 회차의 `settlement_run` 행, 항목·행을 다시 읽어 전과 같은지).
  - 모든 마감 시나리오는 끝에 `assertLedgersIntact(before)`와 `ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate)`을 부른다.

- [ ] **Step 1: 인수 테스트 추가**

```java
@Test void s3_dailyCloseConfirmsBothProvidersWithExpectedHash() { /* S-3: D에 A는 PDF 예시, B는 결제 한 건. D+1에 ①~⑥. D의 1회차 CLOSED, 그룹 항목 2개. A: 순매입 210,000, 정책 1, 요율 0.015000, 수수료 3,150, 예상 입금 206,850. 해시 = ExpectedSnapshot. GET /closes와 /closes/items/detail로도 확인 */ }
@Test void t10e_secondCloseCreatesNoRun() {}
@Test void c1c2_groupWithOpenIssueWaitsForNextRevision() { /* C-1·C-2: dailyWithTamperedPayout으로 A의 순액을 바꿔 PAYOUT_GROSS_MISMATCH. ⑥ → B만 확정, A는 EXCLUDED·OPEN_ISSUE. 종결 뒤 ⑥ → 2회차에 A(N ≠ G, closed_issue_count 1). 1회차 불변 */ }
@Test void c5_partialOnlyGroupIsNotClosedByManualClose() { /* C-5: reconcileWithAcquisitionsFetchedBeforePayouts 흐름으로 PARTIAL만 → 기한 뒤 PAYOUT_UNVERIFIED OPEN → 종결 → 후보 조회와 ⑥ 모두 NOT_FINAL */ }
@Test void c8_heldPayoutClosesAfterManualClose() { /* C-8: status를 HELD로 바꾼 지급 예정 → PAYOUT_HELD OPEN → 제외. 종결 뒤 확정(payout_status HELD, expected_deposit 0) */ }
@Test void c9_providerWithoutRateIsExcluded() { /* C-9: B의 요율 행을 지운다 → B는 NO_FEE_RULE(FEE_MISMATCH가 OPEN이라 OPEN_ISSUE보다 앞 순서임을 확인), A는 확정 */ }
@Test void c10_closeBeforeReconcileOrAfterUploadIsNotReady() { /* C-10: 409 SETTLEMENT_CLOSE_NOT_READY, 회차 0건 */ }
@Test void t11a_closedRunSurvivesRetroactivePolicy() { /* T11-a */ }
@Test void t11b_registeredPolicyBlocksCloseUntilReconciled() { /* T11-b: ⑥ 없이 D+2에 A·B 전액 입금·대사(열린 이슈 0건). 버전 2 등록. ⑥ → 409. 새 원천 없이 다른 영업일로 대사 → A·B에 FEE_MISMATCH OPEN(A 예상 4,200, 실제 3,150, detail에 policyVersion=2). ⑥ → 둘 다 OPEN_ISSUE로 회차 없음(200, 요약은 candidates 2·included 0·excluded 2·adjustments 0·lines 0) */ }
@Test void t11bPrime_closedFeeMismatchReopensUnderNewPolicy() { /* T11-b': A의 지급 예정을 수수료 3,250·순액 206,750으로 변조 → FEE_MISMATCH OPEN(3,150 / 3,250) → 종결 → 버전 2 등록·대사 → OPEN(4,200 / 3,250), closures 1건 */ }
@Test void t11c_depositShortIsAdjustedClosedAndConfirmedLater() { /* T11-c: S-3 뒤 D+2에 206,750 입금, D+3 대사 → DEPOSIT_SHORT OPEN. 조정(A, −100) 201, 그 조정으로 종결. 대사 뒤에도 CLOSED. CLOSE(D) → 2회차에 조정 항목 1개(그룹 항목 없음). 1회차 불변 */ }
@Test void t11d_closedIssueReopensWhenAmountChanges() { /* T11-d */ }
@Test void m5_groupLeftUnmatchedByV10IsClosedManually() { /* M-5: 4b의 recordsLoadedBeforeV10ConflictAndLeaveGroupUnmatched와 같은 상태를 SQL로 만든다(매입 결과 행의 payout_group_id를 NULL로) → PAYOUT_GROSS_MISMATCH 종결 뒤 ⑥ → 확정, 구성 거래 행 0개, our_net 0, payout_gross는 지급 예정대로 */ }
@Test void t10c_preparedRunBlocksDailyJobsUntilResumed() { /* T10-c·T10-a를 API로: hooks.afterCloseChunkCommitted(_, 0)이 예외를 던지게 한다. 처리기가 없는 예외는 MockMvc에서 응답이 되지 않고 perform이 던지므로 assertThatThrownBy(() -> postClose(DAY))로 받는다. 그 뒤 실행 FAILED, 회차 PREPARED, 항목 1개, processed가 거짓인 포함 대상 1개 → ①·②·업로드·⑤·CLOSE(D−1) 모두 409 SETTLEMENT_CLOSE_IN_PROGRESS, 원천·청구·이슈 행 수 그대로 → 훅을 되돌리고 ⑥ 재실행으로 같은 회차 확정, 해시 = 기대 해시 */ }
```

- [ ] **Step 2: 실패 확인 뒤 통과** — `./gradlew --offline :test --tests '*SettlementAcceptanceTest'`. 실패가 구현 결함이면 해당 Task의 코드를 고치고 그 Task의 단위·통합 테스트를 더한다. 설계와 어긋나면 멈추고 보고한다.
- [ ] **Step 3: 기존 시나리오 확인** — 4a·4b의 기존 인수 시나리오는 마감도 수동 종결도 하지 않으므로 기대를 고치지 않고 통과해야 한다. `f2_missingFeeRuleIsReported`의 `finally`는 기반 클래스가 시드를 되돌리므로 그대로 두어도 된다(`INSERT`가 중복이 되지 않는지만 확인한다. 되면 `finally`를 지운다).
- [ ] **Step 4: 결정 기록** — `docs/spec/decisions.md`에 "Phase 4c 영업일 마감 결정 (2026-12-25)" 절을 설계 8장의 항목대로 쓴다. 해시 형식 전문, "HTTP 응답 코드" 표의 새 코드 아홉 개, 4a 절의 이월을 4c로 온 것과 4d로 간 것으로 나누기, 4b 절의 "닫을 수단이 없다"에 닫는 절차 잇기, 고친 4a·4b 테스트 목록(각 Task 커밋 본문에서 모은다), 설계 9장의 이월과 한계, Codex 리뷰 결과(설계서 3회 FAIL·기각 0건·마지막 수정 2건 미검증). "설계서에 없던 것을 구현하며 정한 것"에 이 계획이 정한 것을 적는다: 운영 명령과 준비 트랜잭션이 작업 시작 잠금을 잡는 것, 준비 조건을 채우지 못한 마감의 실행 기록이 `FAILED`로 남는 것, 정책 버전의 같은 내용 판정에 사유를 넣지 않는 것, 요율의 자릿수를 적힌 자릿수로 보는 것, 정책에 설정된 결제사만 받는 것, `settlement_item.adjustment_id`에 외래키를 두지 않은 것, 감사 로그의 이름 표, 실행 요약의 키, 정책 버전 컬럼의 정렬을 `utf8mb4_0900_bin`으로 바꾼 것, 작업 시작 잠금을 잡은 뒤에 시각을 구하는 것.
- [ ] **Step 5: README** — "정산 대사" 절의 제목과 머리말을 4c까지로 고치고 다음을 더한다: V11 전환 조건(활성이 아닌 정책 버전), 일별 실행 순서에 ⑥, 마감이 거부될 때의 대응(선행 조건 네 가지, 미완료 회차), 중단된 마감을 이어 가는 절차와 포기 절차, 후보 조회로 제외 사유를 보는 법, 조정 기록과 수동 종결의 `curl` 예시(PDF의 −100원 예), 정책 버전 등록 예시와 소급의 효과, 해시를 직접 검증하는 방법(형식과 `shasum -a 256`), 새 설정 `settlement.close.chunk-size`, 새 이슈 상태 `CLOSED`.
- [ ] **Step 6: 전체 확인** — `./gradlew --offline :mock-gateway:test --rerun :test --rerun` 전체 PASS. `build/test-results/test/*.xml`과 `mock-gateway/build/test-results/test/*.xml`의 `tests`·`failures`·`errors` 합계를 적는다.
- [ ] **Step 7: 커밋** — "Phase 4c 인수 테스트(T10·T11)와 결정 기록·README".
