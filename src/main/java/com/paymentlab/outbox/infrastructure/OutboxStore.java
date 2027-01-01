package com.paymentlab.outbox.infrastructure;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * outbox_event의 SQL을 모두 둔다(Phase 6c 설계 5.4). 트랜잭션은 열지 않고 호출자의 것에 참여한다.
 * 시각은 마이크로초로 잘라 UTC로 넘긴다.
 */
@Repository
public class OutboxStore {

    private final JdbcTemplate jdbcTemplate;

    public OutboxStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 저장할 이벤트.
     *
     * @param cancelId 결제 완료 이벤트면 null
     */
    public record NewEvent(String eventId, long paymentId, int sequence, String eventType, Long cancelId,
            String payload, Instant createdAt) {
    }

    /** 그 결제의 마지막 순번. 이벤트가 없으면 0. 잠그지 않으므로 호출자가 결제 행을 잠그고 있어야 한다. */
    public int lastSequence(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT COALESCE(MAX(sequence), 0) FROM outbox_event WHERE payment_id = ?",
                Integer.class, paymentId);
    }

    /** 바로 보낼 수 있는 PENDING 행을 넣는다. */
    public void insert(NewEvent event) {
        LocalDateTime now = LocalDateTime.ofInstant(event.createdAt().truncatedTo(ChronoUnit.MICROS),
                ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                + " payload, state, attempt_count, next_attempt_at, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                event.eventId(), event.paymentId(), event.sequence(), event.eventType(), event.cancelId(),
                event.payload(), now, now);
    }
}
