package com.paymentlab.settlement.infrastructure;

import static com.paymentlab.support.ConstraintViolations.MYSQL_DUPLICATE_ENTRY;
import static com.paymentlab.support.ConstraintViolations.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestTime;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
    void onlyOnePolicyVersionCanBeActive() {
        // 정책 테이블은 테스트 사이에 비우지 않으므로 넣은 행은 직접 지운다
        try {
            insertPolicy("test-inactive", false);
            assertViolation(catchThrowable(() -> insertPolicy("test-active", true)),
                    MYSQL_DUPLICATE_ENTRY, "uk_settlement_policy_version_active");
        } finally {
            jdbcTemplate.update("DELETE FROM settlement_policy_version WHERE version LIKE 'test-%'");
        }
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

    private void insertFile(String status, String completeness) {
        jdbcTemplate.update("INSERT INTO import_file (source_type, source, business_date, content_hash, content,"
                + " row_count, inserted_count, duplicate_count, conflict_count, status, completeness, imported_by,"
                + " created_at) VALUES ('TRANSACTIONS', 'A', ?, ?, '', 0, 0, 0, 0, ?, ?, 'op', ?)",
                DATE, "c".repeat(64), status, completeness, AT);
    }

    private void insertPolicy(String version, boolean active) {
        jdbcTemplate.update("INSERT INTO settlement_policy_version (version, active, created_at) VALUES (?, ?, ?)",
                version, active, AT);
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
