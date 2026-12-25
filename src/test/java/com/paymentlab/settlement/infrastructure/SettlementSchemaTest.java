package com.paymentlab.settlement.infrastructure;

import static com.paymentlab.support.ConstraintViolations.MYSQL_DUPLICATE_ENTRY;
import static com.paymentlab.support.ConstraintViolations.MYSQL_FK_CHILD_ROW;
import static com.paymentlab.support.ConstraintViolations.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SettlementSchemaTest extends IntegrationTest {

    private static final int MYSQL_CHECK_VIOLATED = 3819;
    private static final LocalDateTime AT = LocalDateTime.ofInstant(TestTime.BASE_TIME, ZoneOffset.UTC);
    private static final LocalDate DATE = LocalDate.parse("2026-12-16");

    @Test
    void acquisitionRequestIsUniquePerEntryAndRequestId() {
        long first = insertEntry("o-1", "A:TX-1");
        long second = insertEntry("o-2", "A:TX-2");
        insertRequest("ACQ-1", first);

        assertViolation(catchThrowable(() -> insertRequest("ACQ-other", first)),
                MYSQL_DUPLICATE_ENTRY, "uk_acquisition_request_entry");
        assertViolation(catchThrowable(() -> insertRequest("ACQ-1", second)),
                MYSQL_DUPLICATE_ENTRY, "uk_acquisition_request_request_id");
    }

    @Test
    void identifiersAreCaseSensitive() {
        jdbcTemplate.update("INSERT INTO import_file (source_type, source, business_date, content_hash, content,"
                + " row_count, inserted_count, duplicate_count, conflict_count, status, completeness, imported_by,"
                + " created_at) VALUES ('TRANSACTIONS', 'A', ?, ?, ?, 2, 0, 0, 0, 'IMPORTING', 'FINAL', 'op', ?)",
                DATE, "h".repeat(64), new byte[] {1}, AT);
        long fileId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM import_file", Long.class);

        insertTransaction("abc", fileId);
        insertTransaction("ABC", fileId);

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM provider_transaction_record", Long.class))
                .isEqualTo(2);
        assertViolation(catchThrowable(() -> insertTransaction("abc", fileId)),
                MYSQL_DUPLICATE_ENTRY, "uk_provider_transaction");
    }

    @Test
    void jobLockHasExactlyOneRow() {
        assertThat(jdbcTemplate.queryForList("SELECT id FROM settlement_job_lock", Integer.class))
                .containsExactly(1);
        assertViolation(catchThrowable(() -> jdbcTemplate.update("INSERT INTO settlement_job_lock (id) VALUES (2)")),
                MYSQL_CHECK_VIOLATED, "chk_settlement_job_lock_id");
    }

    @Test
    void issueKeyIsUnique() {
        insertIssue("A:TX-1", "NOT_ACQUIRED");
        insertIssue("A:TX-1", "INTERNAL_MISSING");

        assertViolation(catchThrowable(() -> insertIssue("A:TX-1", "NOT_ACQUIRED")),
                MYSQL_DUPLICATE_ENTRY, "uk_reconciliation_issue");
    }

    @Test
    void completenessIsRequiredUnlessRejected() {
        for (String status : new String[] {"LOADING", "LOADED"}) {
            assertViolation(catchThrowable(() -> insertFile(status, null)),
                    MYSQL_CHECK_VIOLATED, "chk_import_file_completeness");
        }
        assertViolation(catchThrowable(() -> insertFile("REJECTED", "FINAL")),
                MYSQL_CHECK_VIOLATED, "chk_import_file_completeness");
        assertViolation(catchThrowable(() -> insertFile("LOADED", "UNKNOWN")),
                MYSQL_CHECK_VIOLATED, "chk_import_file_completeness");

        insertFile("REJECTED", null);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM import_file", Long.class)).isEqualTo(1);
    }

    @Test
    void onlyOnePreparedRunCanExist() {
        insertRun(DATE, 1, "PREPARED", null);

        assertViolation(catchThrowable(() -> insertRun(DATE.plusDays(1), 1, "PREPARED", null)),
                MYSQL_DUPLICATE_ENTRY, "uk_settlement_run_prepared");

        // 끝난 회차는 여럿 있을 수 있다
        insertRun(DATE, 2, "CLOSED", "a".repeat(64));
        insertRun(DATE, 3, "CLOSED", "b".repeat(64));
        insertRun(DATE, 4, "ABORTED", null);
        insertRun(DATE, 5, "ABORTED", null);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_run", Long.class)).isEqualTo(5);
    }

    @Test
    void revisionIsUniquePerBusinessDate() {
        insertRun(DATE, 1, "ABORTED", null);
        insertRun(DATE.plusDays(1), 1, "ABORTED", null);

        assertViolation(catchThrowable(() -> insertRun(DATE, 1, "ABORTED", null)),
                MYSQL_DUPLICATE_ENTRY, "uk_settlement_run_revision");
    }

    @Test
    void closedRunNeedsHashAndOthersMustNotHaveOne() {
        assertViolation(catchThrowable(() -> insertRun(DATE, 1, "CLOSED", null)),
                MYSQL_CHECK_VIOLATED, "chk_settlement_run_hash");
        assertViolation(catchThrowable(() -> insertRun(DATE, 1, "PREPARED", "a".repeat(64))),
                MYSQL_CHECK_VIOLATED, "chk_settlement_run_hash");
        assertViolation(catchThrowable(() -> insertRun(DATE, 1, "ABORTED", "a".repeat(64))),
                MYSQL_CHECK_VIOLATED, "chk_settlement_run_hash");
    }

    @Test
    void sameSourceRefCannotBeItemTwice() {
        long first = insertRun(DATE, 1, "CLOSED", "a".repeat(64));
        long second = insertRun(DATE.plusDays(1), 1, "CLOSED", "b".repeat(64));
        insertGroupItem(first, "PAYOUT:A:pg-1");

        assertViolation(catchThrowable(() -> insertGroupItem(second, "PAYOUT:A:pg-1")),
                MYSQL_DUPLICATE_ENTRY, "uk_settlement_item_source_ref");
        insertGroupItem(second, "PAYOUT:A:PG-1");
    }

    @Test
    void adjustmentAmountCannotBeZero() {
        long itemId = insertGroupItem(insertRun(DATE, 1, "CLOSED", "a".repeat(64)), "PAYOUT:A:pg-1");

        assertViolation(catchThrowable(() -> insertAdjustment("ADJ-1", itemId, 0)),
                MYSQL_CHECK_VIOLATED, "chk_settlement_adjustment_amount");
        insertAdjustment("ADJ-1", itemId, -1);
    }

    @Test
    void policyVersionsDifferingOnlyInCaseAreDistinctRows() {
        feePolicies.register("v2", DATE, Map.of("A", "0.020000"));
        feePolicies.register("V2", DATE, Map.of("A", "0.030000"));
        feePolicies.register("v3", DATE, Map.of());

        assertThat(jdbcTemplate.queryForList("SELECT r.fee_rate FROM settlement_policy_version v"
                + " JOIN settlement_fee_rule r ON r.version = v.version WHERE v.version IN ('v2', 'V2')"
                + " ORDER BY r.fee_rate", BigDecimal.class))
                .containsExactly(new BigDecimal("0.020000"), new BigDecimal("0.030000"));
        // 요율의 외래키도 대소문자를 구분한다
        assertViolation(catchThrowable(() -> jdbcTemplate.update(
                "INSERT INTO settlement_fee_rule (version, provider, fee_rate) VALUES ('V3', 'A', 0.01)")),
                MYSQL_FK_CHILD_ROW, "fk_settlement_fee_rule_version");
    }

    @Test
    void excludedTargetNeedsReasonAndIncludedMustNotHaveOne() {
        long runId = insertRun(DATE, 1, "PREPARED", null);

        assertViolation(catchThrowable(() -> insertTarget(runId, "PAYOUT:A:pg-1", "EXCLUDED", null)),
                MYSQL_CHECK_VIOLATED, "chk_settlement_run_target_reason");
        assertViolation(catchThrowable(() -> insertTarget(runId, "PAYOUT:A:pg-1", "INCLUDED", "OPEN_ISSUE")),
                MYSQL_CHECK_VIOLATED, "chk_settlement_run_target_reason");

        insertTarget(runId, "PAYOUT:A:pg-1", "EXCLUDED", "OPEN_ISSUE");
        insertTarget(runId, "PAYOUT:A:pg-2", "INCLUDED", null);
    }

    @Test
    void payoutAndDepositKeysAreUniqueAndCaseSensitive() {
        insertFile("LOADED", "FINAL");
        long fileId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM import_file", Long.class);

        insertPayout("pg-1", fileId);
        insertPayout("PG-1", fileId);
        assertViolation(catchThrowable(() -> insertPayout("pg-1", fileId)),
                MYSQL_DUPLICATE_ENTRY, "uk_payout_record_group");

        insertDeposit("bt-1", fileId);
        insertDeposit("BT-1", fileId);
        assertViolation(catchThrowable(() -> insertDeposit("bt-1", fileId)),
                MYSQL_DUPLICATE_ENTRY, "uk_deposit_record_bank_transaction");
    }

    @Test
    void failureColumnsAreAllowedOnlyOnFailedRuns() {
        for (String status : new String[] {"RUNNING", "SUCCEEDED", "ABANDONED"}) {
            assertViolation(catchThrowable(() -> insertJobRun(status, "INTERNAL_ERROR", null)),
                    MYSQL_CHECK_VIOLATED, "chk_settlement_job_run_failure");
            assertViolation(catchThrowable(() -> insertJobRun(status, null, "date=2026-12-16 reason=TOO_LARGE")),
                    MYSQL_CHECK_VIOLATED, "chk_settlement_job_run_failure");
        }
        insertJobRun("SUCCEEDED", null, null);
        insertJobRun("FAILED", "SOURCE_FILE_REJECTED", "date=2026-12-16 reason=TOO_LARGE");
        // V12 이전에 실패한 행처럼 둘 다 비어 있어도 된다
        insertJobRun("FAILED", null, null);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_job_run", Long.class)).isEqualTo(3);
    }

    @Test
    void scheduleStateAllowsOnlyTheSingleRow() {
        assertThat(jdbcTemplate.queryForList("SELECT id FROM settlement_schedule_state", Integer.class))
                .containsExactly(1);
        assertViolation(catchThrowable(() -> jdbcTemplate.update(
                "INSERT INTO settlement_schedule_state (id, resume_attempts) VALUES (2, 0)")),
                MYSQL_CHECK_VIOLATED, "chk_settlement_schedule_state_id");
    }

    private void insertJobRun(String status, String failureCode, String failureDetail) {
        jdbcTemplate.update("INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until,"
                + " triggered_by, reason, started_at, failure_code, failure_detail)"
                + " VALUES ('RECONCILE', ?, '*', ?, ?, 'op', '대사', ?, ?, ?)",
                DATE, status, AT, AT, failureCode, failureDetail);
    }

    private void insertFile(String status, String completeness) {
        jdbcTemplate.update("INSERT INTO import_file (source_type, source, business_date, content_hash, content,"
                + " row_count, inserted_count, duplicate_count, conflict_count, status, completeness, imported_by,"
                + " created_at) VALUES ('TRANSACTIONS', 'A', ?, ?, '', 0, 0, 0, 0, ?, ?, 'op', ?)",
                DATE, "c".repeat(64), status, completeness, AT);
    }

    private long insertRun(LocalDate businessDate, int revision, String status, String hash) {
        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, snapshot_hash,"
                + " item_count, prepared_by, prepare_reason, prepared_at) VALUES (?, ?, ?, ?, 0, 'op', '마감', ?)",
                businessDate, revision, status, hash, AT);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM settlement_run", Long.class);
    }

    private void insertTarget(long runId, String sourceRef, String disposition, String exclusionReason) {
        jdbcTemplate.update("INSERT INTO settlement_run_target (run_id, source_ref, kind, disposition,"
                + " exclusion_reason, open_issue_count, closed_issue_count, processed)"
                + " VALUES (?, ?, 'GROUP', ?, ?, 0, 0, FALSE)", runId, sourceRef, disposition, exclusionReason);
    }

    private long insertGroupItem(long runId, String sourceRef) {
        jdbcTemplate.update("INSERT INTO settlement_item (run_id, kind, source_ref, provider, payout_group_id,"
                + " our_net, policy_version, created_at) VALUES (?, 'GROUP', ?, 'A', 'pg-1', 100, '1', ?)",
                runId, sourceRef, AT);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM settlement_item", Long.class);
    }

    private void insertAdjustment(String adjustmentRef, long itemId, long amount) {
        jdbcTemplate.update("INSERT INTO settlement_adjustment (adjustment_ref, target_item_id, amount, reason,"
                + " created_by, created_at) VALUES (?, ?, ?, '조정', 'op', ?)", adjustmentRef, itemId, amount, AT);
    }

    private void insertPayout(String payoutGroupId, long fileId) {
        jdbcTemplate.update("INSERT INTO payout_record (provider, payout_group_id, merchant_id, business_date,"
                + " expected_date, net_amount, fee_amount, currency, status, import_file_id, line_no)"
                + " VALUES ('A', ?, 'M001', ?, ?, -100, 0, 'KRW', 'SCHEDULED', ?, 3)",
                payoutGroupId, DATE, DATE, fileId);
    }

    private void insertDeposit(String bankTransactionId, long fileId) {
        jdbcTemplate.update("INSERT INTO deposit_record (bank_account_ref, bank_transaction_id, payout_ref,"
                + " actual_date, amount, import_file_id, line_no) VALUES ('ACC-1', ?, 'A:pg-1', ?, 100, ?, 3)",
                bankTransactionId, DATE, fileId);
    }

    /** 결제, leg, 원장 행을 직접 넣고 원장 id를 돌려준다. */
    private long insertEntry(String orderRef, String sourceRef) {
        jdbcTemplate.update("INSERT INTO payment (order_ref, channel, member_id, amount, currency, card_group,"
                + " status, version, created_at, updated_at)"
                + " VALUES (?, 'ONLINE', 1, 1000, 'KRW', 'DEFAULT', 'PROCESSING', 0, ?, ?)", orderRef, AT, AT);
        long paymentId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment", Long.class);
        jdbcTemplate.update("INSERT INTO payment_leg (payment_id, method, amount, status, version)"
                + " VALUES (?, 'CARD', 1000, 'PROCESSING', 0)", paymentId);
        long legId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_leg", Long.class);
        jdbcTemplate.update("INSERT INTO payment_entry (leg_id, action, amount, source_ref, created_at)"
                + " VALUES (?, 'AUTHORIZE', 1000, ?, ?)", legId, sourceRef, AT);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_entry", Long.class);
    }

    private void insertRequest(String requestId, long entryId) {
        jdbcTemplate.update("INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider,"
                + " merchant_id, amount, status, business_date, submit_count, version, created_at, updated_at)"
                + " VALUES (?, ?, 'PURCHASE', 'A', 'M001', 1000, 'READY', ?, 0, 0, ?, ?)",
                requestId, entryId, DATE, AT, AT);
    }

    private void insertTransaction(String extTxId, long fileId) {
        jdbcTemplate.update("INSERT INTO provider_transaction_record (provider, kind, ext_tx_id,"
                + " merchant_request_id, amount, occurred_at, business_date, import_file_id, line_no)"
                + " VALUES ('A', 'AUTH', ?, 'M-1', 1000, ?, ?, ?, 3)", extTxId, AT, DATE, fileId);
    }

    private void insertIssue(String sourceRef, String type) {
        jdbcTemplate.update("INSERT INTO reconciliation_issue (stage, source_ref, issue_type, status,"
                + " business_date, first_seen_at, last_seen_at, version)"
                + " VALUES ('ACQUISITION', ?, ?, 'OPEN', ?, ?, ?, 0)", sourceRef, type, DATE, AT, AT);
    }
}
