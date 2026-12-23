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
                + " row_count, inserted_count, duplicate_count, conflict_count, status, imported_by, created_at)"
                + " VALUES ('TRANSACTIONS', 'A', ?, ?, ?, 2, 0, 0, 0, 'IMPORTING', 'op', ?)",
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
