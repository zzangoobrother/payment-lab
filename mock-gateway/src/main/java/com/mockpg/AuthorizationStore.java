package com.mockpg;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 승인 판정을 DB(mock_authorization)에 기록한다. 판정은 requestId 행 하나로 결정되며 requestId 단위로 멱등하다.
 * INSERT와 중복 키 뒤의 재조회는 트랜잭션 없이 각각 autocommit 문장으로 실행한다.
 */
@Component
public class AuthorizationStore {

    /** request_id 컬럼(VARCHAR(64))과 맞춘 requestId 최대 길이. 조회 API 등 모든 입력 검증이 이 값을 쓴다. */
    public static final int REQUEST_ID_MAX_LENGTH = 64;

    static final String APPROVED = "APPROVED";
    static final String DECLINED = "DECLINED";
    static final String NOT_PROCESSED = "NOT_PROCESSED";

    public record Result(String requestId, String status, String extTxId, String declineCode) {
    }

    /** 판정 결과. 기한 안이면 Recorded, 기한이 지났거나 NOT_PROCESSED 행이 있으면 Expired다. */
    public sealed interface Decision permits Recorded, Expired {
    }

    public record Recorded(Result result) implements Decision {
    }

    public record Expired() implements Decision {
    }

    /** 조회 결과. status는 APPROVED / DECLINED / NOT_FOUND / NOT_FOUND_FINAL 중 하나다. */
    public record InquiryView(String requestId, String status, String extTxId, String declineCode, Long amount) {
    }

    static final String NOT_FOUND = "NOT_FOUND";
    static final String NOT_FOUND_FINAL = "NOT_FOUND_FINAL";

    /** 같은 requestId에 다른 금액이 들어왔을 때 던진다. */
    public static class RequestIdConflictException extends RuntimeException {
        public RequestIdConflictException(String requestId) {
            super("requestId 충돌: " + requestId);
        }
    }

    private record Row(String requestId, String status, Long amount, String extTxId, String declineCode) {
    }

    private final JdbcTemplate jdbc;
    private final MockClock clock;
    private final StoreHooks hooks;
    private final String providerId;
    private final Duration window;
    // 호출 카운터는 메모리에만 있어 재시작하면 초기화된다(approvedCount는 DB에서 읽는다)
    private final AtomicLong authorizeCalls = new AtomicLong();
    private final AtomicLong inquireCalls = new AtomicLong();

    public AuthorizationStore(JdbcTemplate jdbc, MockClock clock, StoreHooks hooks,
            @Value("${mockpg.provider-id:A}") String providerId,
            @Value("${mockpg.authorization-window:5m}") Duration window) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.hooks = hooks;
        this.providerId = providerId;
        this.window = window;
    }

    /** 이미 기록된 requestId면 저장된 행으로 응답하고, 아니면 새로 판정해 기록한다. */
    public Decision authorize(String requestId, long amount, String authToken, Instant requestedAt) {
        authorizeCalls.incrementAndGet();
        // 시각은 한 번만 읽어 만료 판정과 created_at에 같은 값을 쓴다
        Instant now = clock.now();
        Row candidate = isExpired(requestedAt, now)
                ? new Row(requestId, NOT_PROCESSED, amount, null, null)
                : decide(requestId, amount, authToken);
        hooks.beforeInsert(requestId, candidate.status());
        Row row = insertOrLoad(candidate, requestedAt, now);
        // NOT_PROCESSED 행은 금액(NULL 가능)과 무관하게 처리하지 않는다
        if (NOT_PROCESSED.equals(row.status())) {
            return new Expired();
        }
        if (row.amount() == null || row.amount() != amount) {
            throw new RequestIdConflictException(requestId);
        }
        return new Recorded(new Result(row.requestId(), row.status(), row.extTxId(), row.declineCode()));
    }

    /**
     * requestId 행 하나로 조회 결과를 판정한다. 행이 없고 기한이 지났으면 NOT_PROCESSED 행을 넣어 확정하며,
     * 승인과 경합해 중복 키가 나면 먼저 커밋된 행으로 답한다. 기한 안에 행이 없으면 아무것도 쓰지 않는다.
     */
    public InquiryView inquire(String requestId, Instant requestedAt) {
        inquireCalls.incrementAndGet();
        // 시각은 한 번만 읽어 만료 판정과 created_at에 같은 값을 쓴다
        Instant now = clock.now();
        Row row = findRow(requestId);
        if (row == null) {
            if (!isExpired(requestedAt, now)) {
                return new InquiryView(requestId, NOT_FOUND, null, null, null);
            }
            hooks.beforeInsert(requestId, NOT_PROCESSED);
            row = insertOrLoad(new Row(requestId, NOT_PROCESSED, null, null, null), requestedAt, now);
        }
        // 확정 미처리 응답에는 행에 금액이 있어도 싣지 않는다
        if (NOT_PROCESSED.equals(row.status())) {
            return new InquiryView(requestId, NOT_FOUND_FINAL, null, null, null);
        }
        return new InquiryView(requestId, row.status(), row.extTxId(), row.declineCode(), row.amount());
    }

    private Row findRow(String requestId) {
        return jdbc.query("""
                SELECT request_id, status, amount, ext_tx_id, decline_code
                FROM mock_authorization WHERE request_id = ?
                """, AuthorizationStore::mapRow, requestId).stream().findFirst().orElse(null);
    }

    private static Row mapRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getString("request_id"), rs.getString("status"),
                rs.getObject("amount", Long.class), rs.getString("ext_tx_id"), rs.getString("decline_code"));
    }

    /** 요청 시각으로부터 경과한 시간이 window를 넘으면 만료다(정확히 window면 유효). */
    boolean isExpired(Instant requestedAt, Instant now) {
        return Duration.between(requestedAt, now).compareTo(window) > 0;
    }

    // 재시작 후에도 기존 결제 원장의 외부 거래 ID를 재사용하지 않는다.
    private Row decide(String requestId, long amount, String authToken) {
        if ("mock-decline".equals(authToken)) {
            return new Row(requestId, DECLINED, amount, null, "CARD_DECLINED");
        }
        return new Row(requestId, APPROVED, amount, providerId + "-" + UUID.randomUUID(), null);
    }

    private Row insertOrLoad(Row candidate, Instant requestedAt, Instant now) {
        try {
            jdbc.update("""
                    INSERT INTO mock_authorization
                        (request_id, status, amount, ext_tx_id, decline_code, requested_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    candidate.requestId(), candidate.status(), candidate.amount(), candidate.extTxId(),
                    candidate.declineCode(), utc(requestedAt), utc(now));
            return candidate;
        } catch (DuplicateKeyException e) {
            // 먼저 들어간 행이 커밋된 뒤의 새 문장이므로 그 행을 읽는다
            return jdbc.queryForObject("""
                    SELECT request_id, status, amount, ext_tx_id, decline_code
                    FROM mock_authorization WHERE request_id = ?
                    """, AuthorizationStore::mapRow, candidate.requestId());
        }
    }

    // JVM 기본 시간대를 거치지 않도록 UTC LocalDateTime을 그대로 바인딩한다
    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public long authorizeCalls() {
        return authorizeCalls.get();
    }

    public long inquireCalls() {
        return inquireCalls.get();
    }

    public long approvedCount() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mock_authorization WHERE status = ?", Long.class, APPROVED);
        return count == null ? 0 : count;
    }

    public void reset() {
        jdbc.update("DELETE FROM mock_authorization");
        authorizeCalls.set(0);
        inquireCalls.set(0);
    }
}
