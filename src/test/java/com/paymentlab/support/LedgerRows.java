package com.paymentlab.support;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 대사의 입력을 SQL로 직접 넣는다. 결제 흐름을 거치지 않아 건수가 많거나 어긋난 입력을 빠르게 만든다. */
public class LedgerRows {

    private static final long AMOUNT = 10_000;

    /** 카드 승인 원장 하나와 그 결제. */
    public record Card(String provider, long entryId, String requestId, String extTxId) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TestTime testTime;
    private final LocalDate day;
    private int sequence;

    /** @param day 청구, 파일, 거래 내역의 영업일 */
    public LedgerRows(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, TestTime testTime,
            LocalDate day) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.testTime = testTime;
        this.day = day;
    }

    /** 여러 행을 한 트랜잭션으로 넣어 빠르게 만든다. */
    public <T> T together(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
    }

    /** LAST_INSERT_ID는 연결마다라 삽입과 조회를 한 트랜잭션에 묶는다. */
    private long insert(String sql, Object... args) {
        return transaction.execute(status -> {
            jdbc.update(sql, args);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
    }

    public Card card(String provider) {
        int no = ++sequence;
        String requestId = "PAY-" + no;
        String extTxId = "EXT-" + no;
        long paymentId = insert("""
                INSERT INTO payment (order_ref, channel, member_id, amount, currency, status, version, created_at,
                    updated_at) VALUES (?, 'ONLINE', 1, ?, 'KRW', 'PAID', 0, ?, ?)""",
                "O-" + no, AMOUNT, now(), now());
        long legId = insert("""
                INSERT INTO payment_leg (payment_id, method, amount, status, version)
                VALUES (?, 'CARD', ?, 'PAID', 0)""", paymentId, AMOUNT);
        long attemptId = insert("""
                INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id, ext_tx_id,
                    amount, status, version, created_at, updated_at)
                VALUES (?, 'AUTHORIZE', 1, ?, ?, ?, ?, 'SUCCEEDED', 0, ?, ?)""",
                legId, provider, requestId, extTxId, AMOUNT, now(), now());
        long entryId = insert("""
                INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)
                VALUES (?, ?, 'AUTHORIZE', ?, ?, ?)""", legId, attemptId, AMOUNT, "E-" + attemptId, now());
        return new Card(provider, entryId, requestId, extTxId);
    }

    /** 적재를 마쳤고 아직 대사에 반영하지 않은 파일. */
    public long file(String type, String provider) {
        return insert("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at)
                VALUES (?, ?, ?, ?, 'x', 1, 1, 0, 0, 'LOADED', 'FINAL', 'ops', ?)""",
                type, provider, day, "H-" + ++sequence, now());
    }

    /** 결제사가 접수한 승인 청구. */
    public void request(Card card) {
        jdbc.update("""
                INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider, merchant_id, amount,
                    status, business_date, submit_count, version, created_at, updated_at)
                VALUES (?, ?, 'PURCHASE', ?, 'M001', ?, 'ACCEPTED', ?, 1, 0, ?, ?)""",
                "ACQ-" + card.entryId(), card.entryId(), card.provider(), AMOUNT, day, now(), now());
    }

    /** 그 청구 ID를 가리키는 ACQUIRED 승인 매입 결과. */
    public long result(long fileId, String provider, String externalId, String requestId, long amount,
            String originalExtTxId, String payoutGroupId) {
        return insert("""
                INSERT INTO acquisition_record (provider, external_acquisition_id, request_id, kind, amount, status,
                    acquired_at, business_date, preceded_submission, original_ext_tx_id, payout_group_id,
                    import_file_id, line_no)
                VALUES (?, ?, ?, 'PURCHASE', ?, 'ACQUIRED', ?, ?, FALSE, ?, ?, ?, 2)""",
                provider, externalId, requestId, amount, now(), day, originalExtTxId, payoutGroupId, fileId);
    }

    /** 청구와 매입 결과. 금액이 승인 금액과 같으면 매입 대사에 불일치가 없다. */
    public void acquired(long fileId, Card card, long amount, String payoutGroupId) {
        request(card);
        result(fileId, card.provider(), "AQ-" + card.entryId(), "ACQ-" + card.entryId(), amount, card.extTxId(),
                payoutGroupId);
    }

    /** 결제사 거래 내역 행. 금액이 승인 금액과 같으면 승인 대사에 불일치가 없다. */
    public void transaction(long fileId, Card card, long amount) {
        insert("""
                INSERT INTO provider_transaction_record (provider, kind, ext_tx_id, merchant_request_id, amount,
                    occurred_at, business_date, import_file_id, line_no)
                VALUES (?, 'AUTH', ?, ?, ?, ?, ?, ?, 2)""",
                card.provider(), card.extTxId(), card.requestId(), amount, now(), day, fileId);
    }
}
