package com.paymentlab.outbox;

import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/** 전송 테스트의 공통 도우미. 결제와 취소 행을 직접 넣고 그 이벤트를 만든다. 본문은 전송만 보므로 최소한만 담는다. */
public abstract class OutboxScenarios extends IntegrationTest {

    protected void insertPayment(long paymentId) {
        LocalDateTime now = utc(testTime.now());
        jdbcTemplate.update("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status,"
                + " version, created_at, updated_at) VALUES (?, ?, 'ONLINE', 1, 100, 'KRW', 'PAID', 0, ?, ?)",
                paymentId, "O-" + paymentId, now, now);
    }

    /** 이벤트 하나를 넣고 ID를 준다. 순번 1은 결제 완료, 그 뒤는 취소이며 취소 행도 함께 넣는다. */
    protected long insertEvent(long paymentId, int sequence) {
        LocalDateTime now = utc(testTime.now());
        Long cancelId = null;
        if (sequence > 1) {
            cancelId = paymentId * 100 + sequence;
            jdbcTemplate.update("INSERT INTO payment_cancel (id, payment_id, card_amount, point_amount, status,"
                    + " created_at, completed_at) VALUES (?, ?, 1, 0, 'COMPLETED', ?, ?)",
                    cancelId, paymentId, now, now);
        }
        jdbcTemplate.update("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                + " payload, state, attempt_count, next_attempt_at, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                "E-" + paymentId + "-" + sequence, paymentId, sequence,
                sequence == 1 ? "PAYMENT_PAID" : "PAYMENT_CANCELED", cancelId, payload(paymentId, sequence), now, now);
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_event WHERE payment_id = ? AND sequence = ?",
                Long.class, paymentId, sequence);
    }

    /** 결제를 만들고 첫 이벤트를 넣는다. */
    protected long insertPaidEvent(long paymentId) {
        insertPayment(paymentId);
        return insertEvent(paymentId, 1);
    }

    protected static String payload(long paymentId, int sequence) {
        return "{\"paymentId\":" + paymentId + ",\"sequence\":" + sequence + ",\"note\":\"한글 \\\"😀\\\"\"}";
    }

    protected Map<String, Object> row(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM outbox_event WHERE id = ?", id);
    }

    protected List<String> states() {
        return jdbcTemplate.queryForList("SELECT state FROM outbox_event ORDER BY payment_id, sequence", String.class);
    }

    protected long countState(String state) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE state = ?", Long.class, state);
    }

    protected static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
