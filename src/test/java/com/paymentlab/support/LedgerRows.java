package com.paymentlab.support;

import com.paymentlab.settlement.domain.PayoutRef;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 정산의 입력(원장, 청구, 원천 파일과 레코드)을 SQL로 직접 넣는다. 결제 흐름을 거치지 않아 많거나 어긋난 입력을 만들기 쉽다. */
public class LedgerRows {

    /** 모든 결제, 원장, 청구의 금액. */
    public static final long AMOUNT = 10_000;

    /** 카드 승인 원장 하나와 그 결제. */
    public record Card(String provider, long legId, long entryId, String requestId, String extTxId) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TestTime testTime;
    private final LocalDate day;
    private int sequence;

    /** @param day 청구, 파일, 원천 레코드의 영업일 */
    public LedgerRows(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, TestTime testTime,
            LocalDate day) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.testTime = testTime;
        this.day = day;
    }

    /** 원장의 승인 청구 ID. */
    public static String acquisitionRequestId(long entryId) {
        return "ACQ-" + entryId;
    }

    /** 여러 행을 한 트랜잭션으로 넣어 빠르게 만든다. */
    public <T> T together(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }

    /** 넣는 행의 시각. */
    public LocalDateTime now() {
        return LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
    }

    /** LAST_INSERT_ID는 연결마다라 삽입과 조회를 한 트랜잭션에 묶는다. */
    private long insert(String sql, Object... args) {
        return transaction.execute(status -> {
            jdbc.update(sql, args);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
    }

    /** 결제, 카드 Leg, 성공한 승인 시도와 원장. */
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
        long entryId = entry(provider, legId, "AUTHORIZE", requestId, extTxId);
        return new Card(provider, legId, entryId, requestId, extTxId);
    }

    /** 승인의 취소 시도와 원장. 요청 ID와 거래 ID는 승인의 것 앞에 "C-"를 붙인다. */
    public long cancel(Card card) {
        return entry(card.provider(), card.legId(), "CANCEL", "C-" + card.requestId(), "C-" + card.extTxId());
    }

    private long entry(String provider, long legId, String action, String requestId, String extTxId) {
        long attemptId = insert("""
                INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id, ext_tx_id,
                    amount, status, version, created_at, updated_at)
                VALUES (?, ?, 1, ?, ?, ?, ?, 'SUCCEEDED', 0, ?, ?)""",
                legId, action, provider, requestId, extTxId, AMOUNT, now(), now());
        return insert("""
                INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)
                VALUES (?, ?, ?, ?, ?, ?)""", legId, attemptId, action, AMOUNT, "E-" + attemptId, now());
    }

    /**
     * 한 번 보낸 청구. 청구 ID는 {@link #acquisitionRequestId}다.
     *
     * @param kind   PURCHASE, REFUND
     * @param status 청구 상태
     */
    public void request(long entryId, String provider, String kind, String status) {
        jdbc.update("""
                INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider, merchant_id, amount,
                    status, business_date, submit_count, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'M001', ?, ?, ?, 1, 0, ?, ?)""",
                acquisitionRequestId(entryId), entryId, kind, provider, AMOUNT, status, day, now(), now());
    }

    /**
     * 적재 파일. 대사에는 반영하지 않은 상태다.
     *
     * @param type   원천 종류
     * @param status 적재 상태(LOADED, LOADING)
     */
    public long file(String type, String provider, String status) {
        return insert("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at)
                VALUES (?, ?, ?, ?, 'x', 1, 1, 0, 0, ?, 'FINAL', 'ops', ?)""",
                type, provider, day, "H-" + ++sequence, status, now());
    }

    /**
     * 매입 결과.
     *
     * @param kind            PURCHASE, REFUND
     * @param status          ACQUIRED, REJECTED
     * @param originalExtTxId 원승인 거래 ID. 없으면 null
     * @param payoutGroupId   지급 그룹. 없으면 null
     */
    public long result(long fileId, String provider, String externalId, String requestId, String kind, long amount,
            String status, String originalExtTxId, String payoutGroupId) {
        return insert("""
                INSERT INTO acquisition_record (provider, external_acquisition_id, request_id, kind, amount, status,
                    acquired_at, business_date, preceded_submission, original_ext_tx_id, payout_group_id,
                    import_file_id, line_no)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?, ?, 2)""",
                provider, externalId, requestId, kind, amount, status, now(), day, originalExtTxId, payoutGroupId,
                fileId);
    }

    /** 결제사가 접수한 승인 청구와 그 ACQUIRED 매입 결과. 금액이 {@link #AMOUNT}면 매입 대사에 불일치가 없다. */
    public void acquired(long fileId, Card card, long amount, String payoutGroupId) {
        request(card.entryId(), card.provider(), "PURCHASE", "ACCEPTED");
        result(fileId, card.provider(), "AQ-" + card.entryId(), acquisitionRequestId(card.entryId()), "PURCHASE",
                amount, "ACQUIRED", card.extTxId(), payoutGroupId);
    }

    /** 매입 영업일이 day인 SCHEDULED 지급 예정. 다음 날 입금 예정이다. */
    public void payout(long fileId, String provider, String payoutGroupId, long net, long fee) {
        jdbc.update("""
                INSERT INTO payout_record (provider, payout_group_id, merchant_id, business_date, expected_date,
                    net_amount, fee_amount, currency, status, import_file_id, line_no)
                VALUES (?, ?, 'M001', ?, ?, ?, ?, 'KRW', 'SCHEDULED', ?, 2)""",
                provider, payoutGroupId, day, day.plusDays(1), net, fee, fileId);
    }

    /** 그 지급 그룹을 가리키는 은행 입금. */
    public void deposit(long fileId, String provider, String payoutGroupId, long amount) {
        jdbc.update("""
                INSERT INTO deposit_record (bank_account_ref, bank_transaction_id, payout_ref, actual_date, amount,
                    import_file_id, line_no)
                VALUES ('BANK-001', ?, ?, ?, ?, ?, 2)""",
                "BT-" + ++sequence, PayoutRef.of(provider, payoutGroupId), day, amount, fileId);
    }

    /** 결제사 거래 내역의 승인 행. 금액이 {@link #AMOUNT}면 승인 대사에 불일치가 없다. */
    public long transaction(long fileId, Card card, long amount) {
        return insert("""
                INSERT INTO provider_transaction_record (provider, kind, ext_tx_id, merchant_request_id, amount,
                    occurred_at, business_date, import_file_id, line_no)
                VALUES (?, 'AUTH', ?, ?, ?, ?, ?, ?, 2)""",
                card.provider(), card.extTxId(), card.requestId(), amount, now(), day, fileId);
    }
}
