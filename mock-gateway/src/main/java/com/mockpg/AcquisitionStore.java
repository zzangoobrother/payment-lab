package com.mockpg;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 매입 청구 접수를 DB(mock_acquisition)에 기록한다. 판정은 requestId 행 하나로 고정되고,
 * 같은 원거래에 대한 판정은 원거래 행(mock_authorization)의 FOR UPDATE 잠금으로 직렬화한다.
 * 잠금 순서는 원거래 행 → 닫힘 행(공유)이며, 닫기(PayoutStore.close)는 닫힘 행만 잠근다.
 */
@Component
public class AcquisitionStore {

    static final String PURCHASE = "PURCHASE";
    static final String REFUND = "REFUND";

    static final String ACCEPTED = "ACCEPTED";
    static final String REJECTED = "REJECTED";

    static final String ACQUIRED = "ACQUIRED";
    /** 매입 결과를 내지 않는다(DROP 장애). */
    static final String NONE = "NONE";

    static final String ALREADY_CANCELED = "ALREADY_CANCELED";
    static final String ORIGINAL_NOT_FOUND = "ORIGINAL_NOT_FOUND";
    static final String AMOUNT_MISMATCH = "AMOUNT_MISMATCH";
    static final String ALREADY_ACQUIRED = "ALREADY_ACQUIRED";
    static final String PURCHASE_NOT_FOUND = "PURCHASE_NOT_FOUND";
    static final String CANCEL_NOT_FOUND = "CANCEL_NOT_FOUND";
    static final String ALREADY_REFUNDED = "ALREADY_REFUNDED";

    /** 청구 내용. requestId를 뺀 6개 필드가 같아야 같은 요청이다. */
    public record Claim(String requestId, String kind, String originalExtTxId, String cancelExtTxId, long amount,
            String merchantId, LocalDate businessDate) {
    }

    public record AcquisitionView(String requestId, String status, String rejectCode, LocalDate acquisitionDate) {
    }

    /** 접수 응답과, 커밋 뒤 응답을 늦출 시간(DELAY_RESPONSE 장애). */
    public record Accepted(AcquisitionView view, long delayMillis) {
    }

    /** 같은 requestId에 다른 내용이 들어왔을 때 던진다. */
    public static class RequestIdConflictException extends RuntimeException {
        public RequestIdConflictException(String requestId) {
            super("requestId 충돌: " + requestId);
        }
    }

    private record Row(Claim claim, String status, String rejectCode, LocalDate acquisitionDate) {
    }

    private record Original(String status, long amount) {
    }

    private record Cancellation(String originalExtTxId, long amount) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MockClock clock;
    private final MockBusinessDays businessDays;
    private final StoreHooks hooks;
    private final AcquisitionFaults faults;
    private final PayoutStore payouts;
    private final String providerId;
    // 호출 카운터는 메모리에만 있어 재시작하면 초기화된다(acceptedCount는 DB에서 읽는다)
    private final AtomicLong acquisitionCalls = new AtomicLong();

    public AcquisitionStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, MockClock clock,
            MockBusinessDays businessDays, StoreHooks hooks, AcquisitionFaults faults,
            PayoutStore payouts, @Value("${mockpg.provider-id:A}") String providerId) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
        this.businessDays = businessDays;
        this.hooks = hooks;
        this.faults = faults;
        this.payouts = payouts;
        this.providerId = providerId;
    }

    public Accepted accept(Claim claim) {
        acquisitionCalls.incrementAndGet();
        return tx.execute(status -> decide(claim));
    }

    private Accepted decide(Claim claim) {
        Row existing = findRow(claim.requestId());
        if (existing != null) {
            return new Accepted(replay(existing, claim), 0);
        }
        hooks.beforeOriginalLock(claim.requestId());
        Original original = lockOriginal(claim.originalExtTxId());
        hooks.afterOriginalLocked(claim.requestId());
        // 잠금을 기다리는 사이 같은 id 요청이 들어갔을 수 있다
        existing = findRow(claim.requestId());
        if (existing != null) {
            return new Accepted(replay(existing, claim), 0);
        }
        // 접수를 커밋할 때까지 영업일이 닫히지 않게, 닫힌 영업일을 판정 전에 공유 잠금으로 읽는다
        LocalDate closedThrough = payouts.lockClosedThroughShared();
        hooks.afterClosedThroughRead(claim.requestId());
        // 잠금을 기다린 시간이 매입 영업일에 반영되도록 잠금 뒤에 읽고, 영업일과 접수 시각에 같은 값을 쓴다
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        String rejectCode = PURCHASE.equals(claim.kind()) ? judgePurchase(claim, original) : judgeRefund(claim);
        Row row = rejectCode == null
                ? new Row(claim, ACCEPTED, null, acquisitionDate(claim.businessDate(), now, closedThrough))
                : new Row(claim, REJECTED, rejectCode, null);
        String resultStatus = null;
        long delayMillis = 0;
        if (rejectCode == null) {
            resultStatus = ACQUIRED;
            // 장애는 접수가 처음 ACCEPTED로 기록될 때만 소비한다. 재전송은 위에서 끝난다
            AcquisitionFaults.Fault fault = faults.take(claim.requestId());
            if (fault != null) {
                switch (fault.action()) {
                    case DELAY_RESPONSE -> delayMillis = fault.value();
                    case DROP -> resultStatus = NONE;
                    case REJECT -> resultStatus = REJECTED;
                    case DELAY -> row = new Row(claim, ACCEPTED, null, row.acquisitionDate().plusDays(fault.value()));
                }
            }
        }
        // 매입되는 접수만 지급 그룹에 들어간다. DELAY로 밀렸으면 밀린 날짜의 그룹이다
        String payoutGroupId = ACQUIRED.equals(resultStatus)
                ? payouts.groupId(claim.merchantId(), row.acquisitionDate())
                : null;
        try {
            insert(row, resultStatus, payoutGroupId, now);
        } catch (DuplicateKeyException e) {
            // 원거래 행이 없으면 잠금이 없어, 같은 requestId가 먼저 들어갈 수 있다
            Row loaded = findRow(claim.requestId());
            if (loaded == null) {
                throw e;
            }
            return new Accepted(replay(loaded, claim), 0);
        }
        return new Accepted(view(row), delayMillis);
    }

    private String judgePurchase(Claim claim, Original original) {
        // 전액 취소된 원승인만 거절한다. 부분 취소된 원승인은 승인 원금으로 매입을 받는다
        if (original != null && canceledSum(claim.originalExtTxId()) >= original.amount()) {
            return ALREADY_CANCELED;
        }
        if (original == null || !AuthorizationStore.APPROVED.equals(original.status())) {
            return ORIGINAL_NOT_FOUND;
        }
        if (original.amount() != claim.amount()) {
            return AMOUNT_MISMATCH;
        }
        return hasAcceptedPurchase(claim.originalExtTxId()) ? ALREADY_ACQUIRED : null;
    }

    private String judgeRefund(Claim claim) {
        if (!hasAcceptedPurchase(claim.originalExtTxId())) {
            return PURCHASE_NOT_FOUND;
        }
        // cancel_ext_tx_id 컬럼은 대소문자를 무시하므로, 변형된 ID로 같은 취소가 두 번 환불되지 않게 bin으로 비교한다
        Cancellation cancellation = jdbc.query("""
                SELECT original_ext_tx_id, amount FROM mock_cancellation
                WHERE cancel_ext_tx_id COLLATE utf8mb4_0900_bin = ? AND status = 'CANCELED'
                """, (rs, i) -> new Cancellation(rs.getString("original_ext_tx_id"), rs.getLong("amount")),
                claim.cancelExtTxId()).stream().findFirst().orElse(null);
        if (cancellation == null || !cancellation.originalExtTxId().equals(claim.originalExtTxId())) {
            return CANCEL_NOT_FOUND;
        }
        if (cancellation.amount() != claim.amount()) {
            return AMOUNT_MISMATCH;
        }
        return exists("SELECT COUNT(*) FROM mock_acquisition WHERE refund_cancel = ?", claim.cancelExtTxId())
                ? ALREADY_REFUNDED : null;
    }

    private long canceledSum(String originalExtTxId) {
        Long sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM mock_cancellation
                WHERE original_ext_tx_id = ? AND status = 'CANCELED'
                """, Long.class, originalExtTxId);
        return sum == null ? 0 : sum;
    }

    private boolean hasAcceptedPurchase(String originalExtTxId) {
        return exists("SELECT COUNT(*) FROM mock_acquisition WHERE purchase_original = ?", originalExtTxId);
    }

    private boolean exists(String countSql, String key) {
        Long count = jdbc.queryForObject(countSql, Long.class, key);
        return count != null && count > 0;
    }

    /** 요청의 영업일, "접수한 Mock 영업일 − 1일", "마지막으로 닫힌 영업일 + 1일" 중 가장 늦은 날이다. */
    private LocalDate acquisitionDate(LocalDate requested, Instant now, LocalDate closedThrough) {
        LocalDate date = latest(requested, businessDays.dateOf(now).minusDays(1));
        return closedThrough == null ? date : latest(date, closedThrough.plusDays(1));
    }

    private static LocalDate latest(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    private Original lockOriginal(String originalExtTxId) {
        return jdbc.query("""
                SELECT status, amount FROM mock_authorization WHERE ext_tx_id = ? FOR UPDATE
                """, (rs, i) -> new Original(rs.getString("status"), rs.getLong("amount")), originalExtTxId)
                .stream().findFirst().orElse(null);
    }

    private Row findRow(String requestId) {
        return jdbc.query("""
                SELECT request_id, kind, original_ext_tx_id, cancel_ext_tx_id, amount, merchant_id,
                    requested_business_date, status, reject_code, acquisition_date
                FROM mock_acquisition WHERE request_id = ?
                """, (rs, i) -> new Row(
                        new Claim(rs.getString("request_id"), rs.getString("kind"),
                                rs.getString("original_ext_tx_id"), rs.getString("cancel_ext_tx_id"),
                                rs.getLong("amount"), rs.getString("merchant_id"),
                                rs.getObject("requested_business_date", LocalDate.class)),
                        rs.getString("status"), rs.getString("reject_code"),
                        rs.getObject("acquisition_date", LocalDate.class)),
                requestId).stream().findFirst().orElse(null);
    }

    private void insert(Row row, String resultStatus, String payoutGroupId, Instant now) {
        Claim claim = row.claim();
        boolean accepted = ACCEPTED.equals(row.status());
        jdbc.update("""
                INSERT INTO mock_acquisition
                    (request_id, kind, original_ext_tx_id, cancel_ext_tx_id, amount, merchant_id,
                     requested_business_date, status, reject_code, acquisition_date, result_status,
                     external_acquisition_id, accepted_at, payout_group_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, claim.requestId(), claim.kind(), claim.originalExtTxId(), claim.cancelExtTxId(), claim.amount(),
                claim.merchantId(), claim.businessDate(), row.status(), row.rejectCode(), row.acquisitionDate(),
                resultStatus, accepted ? providerId + "-ACQ-" + UUID.randomUUID() : null,
                // JVM 기본 시간대를 거치지 않도록 UTC LocalDateTime을 그대로 바인딩한다
                LocalDateTime.ofInstant(now, ZoneOffset.UTC), payoutGroupId);
    }

    private static AcquisitionView replay(Row row, Claim claim) {
        if (!Objects.equals(row.claim(), claim)) {
            throw new RequestIdConflictException(claim.requestId());
        }
        return view(row);
    }

    private static AcquisitionView view(Row row) {
        return new AcquisitionView(row.claim().requestId(), row.status(), row.rejectCode(), row.acquisitionDate());
    }

    public long acquisitionCalls() {
        return acquisitionCalls.get();
    }

    public long acceptedCount() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mock_acquisition WHERE status = ?", Long.class, ACCEPTED);
        return count == null ? 0 : count;
    }

    public void reset() {
        jdbc.update("DELETE FROM mock_acquisition");
        acquisitionCalls.set(0);
    }
}
