package com.mockpg;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.NoSuchElementException;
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
 * 취소 판정을 DB(mock_cancellation)에 기록한다. 판정은 cancelRequestId 행 하나로 고정되고,
 * 한 원거래에는 성공한 취소의 합이 승인 금액을 넘지 않는 한 여러 건이 성공할 수 있다.
 * 같은 원거래에 대한 판정은 원거래 행(mock_authorization)의 FOR UPDATE 잠금으로 직렬화한다.
 * 승인 저장소와 달리 한 트랜잭션(READ_COMMITTED) 안에서 조회·잠금·재조회·INSERT를 수행한다.
 */
@Component
public class CancellationStore {

    static final String CANCELED = "CANCELED";
    static final String REJECTED = "REJECTED";
    static final String NOT_PROCESSED = "NOT_PROCESSED";
    static final String CONFLICTED = "CONFLICTED";
    static final String PENDING = "PENDING";

    static final String ORIGINAL_NOT_APPROVED = "ORIGINAL_NOT_APPROVED";
    static final String AMOUNT_EXCEEDED = "AMOUNT_EXCEEDED";
    static final String TEST_REJECT = "TEST_REJECT";

    public record CancelView(String cancelRequestId, String status, String cancelExtTxId, String rejectCode,
            Long amount) {
    }

    /** 취소 요청의 판정 결과. */
    public sealed interface CancelDecision
            permits Recorded, Held, AlreadyCanceled, RequestConflict, Expired, Dropped {
    }

    /** 확정 판정(CANCELED 또는 REJECTED). delayMillis가 0보다 크면 커밋 뒤 응답을 지연시킨다. */
    public record Recorded(CancelView view, long delayMillis) implements CancelDecision {
        public Recorded(CancelView view) {
            this(view, 0);
        }
    }

    public record Held(String cancelRequestId) implements CancelDecision {
    }

    public record AlreadyCanceled() implements CancelDecision {
    }

    public record RequestConflict() implements CancelDecision {
    }

    public record Expired() implements CancelDecision {
    }

    /** DROP_BEFORE_SAVE 장애로 아무것도 저장하지 않고 버린 요청. */
    public record Dropped() implements CancelDecision {
    }

    /** 조회의 originalExtTxId가 저장된 행의 원거래와 다르다(컨트롤러가 400으로 바꾼다). */
    public static class OriginalMismatchException extends RuntimeException {
        public OriginalMismatchException() {
            super("원거래 불일치");
        }
    }

    static final String NOT_FOUND = "NOT_FOUND";
    static final String NOT_FOUND_FINAL = "NOT_FOUND_FINAL";
    static final String CONFLICT = "CONFLICT";

    private record Row(String cancelRequestId, String originalExtTxId, String status, Long amount,
            String cancelExtTxId, String rejectCode) {
        CancelView view() {
            return new CancelView(cancelRequestId, status, cancelExtTxId, rejectCode, amount);
        }
    }

    private record Original(String extTxId, String status, long amount) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MockClock clock;
    private final StoreHooks hooks;
    private final CancellationFaults faults;
    private final String providerId;
    private final Duration window;
    // 호출 카운터는 메모리에만 있어 재시작하면 초기화된다(canceledCount는 DB에서 읽는다)
    private final AtomicLong cancelCalls = new AtomicLong();
    private final AtomicLong cancelInquireCalls = new AtomicLong();

    public CancellationStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, MockClock clock,
            StoreHooks hooks, CancellationFaults faults,
            @Value("${mockpg.provider-id:A}") String providerId,
            @Value("${mockpg.authorization-window:5m}") Duration window) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
        this.hooks = hooks;
        this.faults = faults;
        this.providerId = providerId;
        this.window = window;
    }

    public CancelDecision cancel(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt) {
        cancelCalls.incrementAndGet();
        // 시각은 한 번만 읽어 기한 판정과 저장 시각에 같은 값을 쓴다
        Instant now = clock.now();
        return tx.execute(status -> decide(cancelRequestId, originalExtTxId, amount, requestedAt, now));
    }

    /**
     * 취소 조회. 행이 있으면 잠금 없이 저장된 판정을 돌려주고, 기한 안의 미기록은 아무것도 쓰지 않는다.
     * 기한이 지난 미기록만 원거래 잠금 아래에서 CONFLICTED(남은 금액 0) 또는 NOT_PROCESSED(tombstone)로 고정한다.
     */
    public CancelView inquire(String cancelRequestId, String originalExtTxId, Instant requestedAt) {
        cancelInquireCalls.incrementAndGet();
        Instant now = clock.now();
        Row existing = findRow(cancelRequestId, false);
        if (existing != null) {
            return inquiryView(existing, originalExtTxId);
        }
        if (!isExpired(requestedAt, now)) {
            return new CancelView(cancelRequestId, NOT_FOUND, null, null, null);
        }
        return tx.execute(status -> {
            hooks.beforeOriginalLock(cancelRequestId);
            Original original = lockOriginal(originalExtTxId);
            hooks.afterOriginalLocked(cancelRequestId);
            // 잠금을 기다리는 사이 들어간 요청이 있을 수 있다
            Row again = findRow(cancelRequestId, false);
            if (again != null) {
                return inquiryView(again, originalExtTxId);
            }
            String canonicalId = canonicalId(original, originalExtTxId);
            // 앞선 부분 취소만으로는 충돌이 아니다. 남은 금액이 없을 때만 CONFLICTED다
            boolean fullyCanceled = original != null
                    && canceledSum(canonicalId, cancelRequestId) >= original.amount();
            String rowStatus = fullyCanceled ? CONFLICTED : NOT_PROCESSED;
            Row stored = insertOrLoad(new Row(cancelRequestId, canonicalId, rowStatus, null, null, null),
                    requestedAt, now);
            return inquiryView(stored, originalExtTxId);
        });
    }

    private CancelView inquiryView(Row row, String originalExtTxId) {
        if (!row.originalExtTxId().equals(originalExtTxId)) {
            throw new OriginalMismatchException();
        }
        String shown = switch (row.status()) {
            case NOT_PROCESSED -> NOT_FOUND_FINAL;
            case CONFLICTED -> CONFLICT;
            default -> row.status();
        };
        // 확정 응답(CANCELED, REJECTED)만 금액·ID·거절 코드를 갖는다. 행이 만들어진 경로와 무관하게 계약을 고정한다
        if (!CANCELED.equals(shown) && !REJECTED.equals(shown)) {
            return new CancelView(row.cancelRequestId(), shown, null, null, null);
        }
        return new CancelView(row.cancelRequestId(), shown, row.cancelExtTxId(), row.rejectCode(), row.amount());
    }

    private CancelDecision decide(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt,
            Instant now) {
        Row existing = findRow(cancelRequestId, false);
        if (existing != null) {
            return replay(existing, originalExtTxId, amount);
        }
        hooks.beforeOriginalLock(cancelRequestId);
        Original original = lockOriginal(originalExtTxId);
        hooks.afterOriginalLocked(cancelRequestId);
        // 잠금을 기다리는 사이 같은 id 요청이 들어갔을 수 있다
        existing = findRow(cancelRequestId, false);
        if (existing != null) {
            return replay(existing, originalExtTxId, amount);
        }
        // 신규 판정일 때만 예약을 소비한다. 기존 행 재생은 예약을 건드리지 않는다
        CancellationFaults.Fault fault = faults.take(originalExtTxId);
        if (fault != null && fault.action() == CancellationFaults.Action.DROP_BEFORE_SAVE) {
            return new Dropped();
        }
        // 이후의 비교·저장은 요청 문자열이 아니라 잠근 승인 행의 ext_tx_id를 쓴다(행이 없으면 요청 문자열)
        String canonicalId = canonicalId(original, originalExtTxId);
        Row row = judge(cancelRequestId, canonicalId, amount, original, isExpired(requestedAt, now), fault);
        Row stored = insertOrLoad(row, requestedAt, now);
        if (stored != row) {
            return replay(stored, originalExtTxId, amount);
        }
        long delay = fault != null && fault.action() == CancellationFaults.Action.DELAY_AFTER_SAVE
                ? fault.delayMillis() : 0;
        return toDecision(stored, delay);
    }

    /**
     * 신규 판정. 원거래 잠금 아래에서 부른다.
     * 순서: 남은 금액 초과(충돌) → 기한 → 장애 예약 → 원거래 상태 → 승인 금액 초과 → 성공.
     * HOLD로 멈춘 요청은 CANCELED가 아니라서 합에 들어가지 않는다.
     */
    private Row judge(String cancelRequestId, String originalExtTxId, long amount, Original original,
            boolean expired, CancellationFaults.Fault fault) {
        long canceled = canceledSum(originalExtTxId, cancelRequestId);
        if (canceled > 0 && (original == null || amount > original.amount() - canceled)) {
            return new Row(cancelRequestId, originalExtTxId, CONFLICTED, amount, null, null);
        }
        if (expired) {
            return new Row(cancelRequestId, originalExtTxId, NOT_PROCESSED, amount, null, null);
        }
        if (fault != null && fault.action() == CancellationFaults.Action.REJECT) {
            return new Row(cancelRequestId, originalExtTxId, REJECTED, amount, null, TEST_REJECT);
        }
        if (fault != null && fault.action() == CancellationFaults.Action.HOLD) {
            return new Row(cancelRequestId, originalExtTxId, PENDING, amount, null, null);
        }
        if (original == null || !"APPROVED".equals(original.status())) {
            return new Row(cancelRequestId, originalExtTxId, REJECTED, amount, null, ORIGINAL_NOT_APPROVED);
        }
        // 성공한 취소가 있으면 위에서 남은 금액을 이미 확인했으므로, 여기 걸리는 것은 첫 취소뿐이다
        if (amount > original.amount()) {
            return new Row(cancelRequestId, originalExtTxId, REJECTED, amount, null, AMOUNT_EXCEEDED);
        }
        return new Row(cancelRequestId, originalExtTxId, CANCELED, amount,
                providerId + "-C-" + UUID.randomUUID(), null);
    }

    /**
     * 같은 cancelRequestId 행이 있을 때의 재생 규칙. 조회 경로가 만든 행은 amount가 NULL일 수 있어
     * 금액 비교보다 먼저 저장된 판정을 따른다.
     */
    private CancelDecision replay(Row row, String originalExtTxId, long amount) {
        if (!row.originalExtTxId().equals(originalExtTxId)) {
            return new RequestConflict();
        }
        if (row.amount() == null) {
            return switch (row.status()) {
                case NOT_PROCESSED -> new Expired();
                case CONFLICTED -> new AlreadyCanceled();
                default -> new RequestConflict();
            };
        }
        if (row.amount() != amount) {
            return new RequestConflict();
        }
        return toDecision(row, 0);
    }

    private CancelDecision toDecision(Row row, long delayMillis) {
        return switch (row.status()) {
            case PENDING -> new Held(row.cancelRequestId());
            case NOT_PROCESSED -> new Expired();
            case CONFLICTED -> new AlreadyCanceled();
            default -> new Recorded(row.view(), delayMillis);
        };
    }

    /** HOLD로 멈춘 요청을 신규 판정과 같은 규칙(기한 검사와 장애 예약만 제외)으로 확정한다. */
    public CancelView release(String cancelRequestId) {
        Instant now = clock.now();
        return tx.execute(status -> {
            Row row = findRow(cancelRequestId, false);
            if (row == null) {
                throw new NoSuchElementException("취소 요청 없음");
            }
            if (!PENDING.equals(row.status())) {
                return row.view();
            }
            Original original = lockOriginal(row.originalExtTxId());
            row = findRow(cancelRequestId, true);
            if (!PENDING.equals(row.status())) {
                return row.view();
            }
            String canonicalId = canonicalId(original, row.originalExtTxId());
            Row decided = judge(cancelRequestId, canonicalId, row.amount(), original, false, null);
            jdbc.update("""
                    UPDATE mock_cancellation
                    SET status = ?, cancel_ext_tx_id = ?, reject_code = ?, updated_at = ?
                    WHERE cancel_request_id = ?
                    """, decided.status(), decided.cancelExtTxId(), decided.rejectCode(), utc(now),
                    cancelRequestId);
            return decided.view();
        });
    }

    private static String canonicalId(Original original, String requested) {
        return original != null ? original.extTxId() : requested;
    }

    private Original lockOriginal(String originalExtTxId) {
        return jdbc.query("""
                SELECT ext_tx_id, status, amount FROM mock_authorization WHERE ext_tx_id = ? FOR UPDATE
                """, (rs, i) -> new Original(rs.getString("ext_tx_id"), rs.getString("status"), rs.getLong("amount")), originalExtTxId)
                .stream().findFirst().orElse(null);
    }

    private long canceledSum(String originalExtTxId, String exceptRequestId) {
        Long sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM mock_cancellation
                WHERE original_ext_tx_id = ? AND status = 'CANCELED' AND cancel_request_id <> ?
                """, Long.class, originalExtTxId, exceptRequestId);
        return sum == null ? 0 : sum;
    }

    private Row findRow(String cancelRequestId, boolean forUpdate) {
        return jdbc.query("""
                SELECT cancel_request_id, original_ext_tx_id, status, amount, cancel_ext_tx_id, reject_code
                FROM mock_cancellation WHERE cancel_request_id = ?
                """ + (forUpdate ? " FOR UPDATE" : ""), CancellationStore::mapRow, cancelRequestId)
                .stream().findFirst().orElse(null);
    }

    private static Row mapRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getString("cancel_request_id"), rs.getString("original_ext_tx_id"),
                rs.getString("status"), rs.getObject("amount", Long.class), rs.getString("cancel_ext_tx_id"),
                rs.getString("reject_code"));
    }

    /** 기본키 중복이면 먼저 들어간 행을 읽어 돌려준다(원거래 행이 없어 잠금이 없는 경우의 방어). */
    private Row insertOrLoad(Row row, Instant requestedAt, Instant now) {
        try {
            jdbc.update("""
                    INSERT INTO mock_cancellation
                        (cancel_request_id, original_ext_tx_id, status, amount, cancel_ext_tx_id, reject_code,
                         requested_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, row.cancelRequestId(), row.originalExtTxId(), row.status(), row.amount(),
                    row.cancelExtTxId(), row.rejectCode(), utc(requestedAt), utc(now), utc(now));
            return row;
        } catch (DuplicateKeyException e) {
            Row loaded = findRow(row.cancelRequestId(), false);
            if (loaded == null) {
                throw e;
            }
            return loaded;
        }
    }

    /** 요청 시각으로부터 경과한 시간이 window를 넘으면 만료다(정확히 window면 유효). */
    private boolean isExpired(Instant requestedAt, Instant now) {
        return Duration.between(requestedAt, now).compareTo(window) > 0;
    }

    // JVM 기본 시간대를 거치지 않도록 UTC LocalDateTime을 그대로 바인딩한다
    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public long cancelCalls() {
        return cancelCalls.get();
    }

    public long cancelInquireCalls() {
        return cancelInquireCalls.get();
    }

    public long canceledCount() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mock_cancellation WHERE status = ?", Long.class, CANCELED);
        return count == null ? 0 : count;
    }

    public void reset() {
        jdbc.update("DELETE FROM mock_cancellation");
        faults.clear();
        cancelCalls.set(0);
        cancelInquireCalls.set(0);
    }
}
