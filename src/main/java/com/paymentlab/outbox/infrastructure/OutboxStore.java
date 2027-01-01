package com.paymentlab.outbox.infrastructure;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * outbox_event의 SQL을 모두 둔다(Phase 6c 설계 5.4). 선점만 자기 트랜잭션을 열고, 저장은 호출자의 것에 참여하며,
 * 전송 결과의 기록은 UPDATE 한 문장이라 따로 열지 않는다.
 * 시각은 마이크로초로 잘라 UTC로 넘긴다.
 */
@Repository
public class OutboxStore {

    /** 선점할 수 있는 조건. 자리표시자 둘은 지금 시각이다. */
    private static final String CLAIMABLE = "e.state = 'PENDING' AND e.next_attempt_at <= ?"
            + " AND (e.lease_until IS NULL OR e.lease_until < ?)"
            + " AND NOT EXISTS (SELECT 1 FROM outbox_event p"
            + " WHERE p.payment_id = e.payment_id AND p.sequence < e.sequence AND p.state <> 'SENT')";

    /** 앞에서 읽은 마지막 후보 뒤부터 읽는다. 맨 앞의 {@code >=}는 인덱스 범위를 좁히려는 것이다. */
    private static final String CANDIDATES = "SELECT e.id, e.next_attempt_at FROM outbox_event e WHERE "
            + CLAIMABLE + " AND e.next_attempt_at >= ? AND (e.next_attempt_at > ?"
            + " OR (e.next_attempt_at = ? AND e.id > ?)) ORDER BY e.next_attempt_at, e.id LIMIT ?";

    private static final String LOCK = "SELECT e.id, e.event_id, e.payment_id, e.payload, e.attempt_count"
            + " FROM outbox_event e WHERE e.id = ? AND " + CLAIMABLE + " FOR UPDATE OF e SKIP LOCKED";

    /** 전송 결과를 적는 조건. 선점 기한은 보지 않는다. 아무도 가져가지 않았으면 기한이 지나도 기록한다. */
    private static final String OWNED = " WHERE id = ? AND state = 'PENDING' AND lease_owner = ?";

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

    private record Candidate(long id, LocalDateTime nextAttemptAt) {
    }

    /** 선점한 이벤트. attemptCount는 이번 전송 전까지의 횟수다. */
    public record ClaimedEvent(long id, String eventId, long paymentId, String payload, int attemptCount,
            Instant leaseUntil) {
    }

    /**
     * 보낼 수 있는 이벤트를 {@code next_attempt_at, id} 순으로 {@code limit}개까지 선점한다(설계 5.6). 보낼 수 있다는
     * 것은 PENDING이고 시각이 됐으며, 선점이 없거나 만료됐고, 같은 결제의 앞 이벤트가 모두 SENT라는 뜻이다.
     * 그래서 한 선점에 한 결제의 이벤트는 한 건이다. 짧은 트랜잭션이며 outbox_event 행만 잠근다.
     *
     * <p>후보는 잠그지 않고 읽고, ID로 하나씩 {@code SKIP LOCKED}를 걸며 같은 조건을 다시 본다. 조건을 모두 적용한
     * 뒤에 개수를 제한해야 하므로, 모자라면 후보가 더 없을 때까지 그 뒤를 읽는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ClaimedEvent> claim(String owner, Instant now, Duration lease, int limit) {
        LocalDateTime at = utc(now);
        Instant leaseUntil = now.plus(lease).truncatedTo(ChronoUnit.MICROS);
        List<ClaimedEvent> claimed = new ArrayList<>();
        Candidate after = new Candidate(0, utc(Instant.EPOCH));
        while (claimed.size() < limit) {
            List<Candidate> candidates = jdbcTemplate.query(CANDIDATES,
                    (rs, rowNum) -> new Candidate(rs.getLong(1), rs.getObject(2, LocalDateTime.class)),
                    at, at, after.nextAttemptAt(), after.nextAttemptAt(), after.nextAttemptAt(), after.id(), limit);
            for (Candidate candidate : candidates) {
                if (claimed.size() == limit) {
                    break;
                }
                List<ClaimedEvent> locked = jdbcTemplate.query(LOCK,
                        (rs, rowNum) -> new ClaimedEvent(rs.getLong("id"), rs.getString("event_id"),
                                rs.getLong("payment_id"), rs.getString("payload"), rs.getInt("attempt_count"),
                                leaseUntil),
                        candidate.id(), at, at);
                for (ClaimedEvent event : locked) {
                    jdbcTemplate.update("UPDATE outbox_event SET lease_owner = ?, lease_until = ? WHERE id = ?",
                            owner, utc(leaseUntil), event.id());
                    claimed.add(event);
                }
            }
            if (candidates.size() < limit) {
                break;
            }
            after = candidates.getLast();
        }
        return claimed;
    }

    /** 보냈다고 적는다. 아래 네 기록은 선점을 잃었거나 이미 끝난 이벤트면 아무것도 바꾸지 않고 0을 돌려준다. */
    public int markSent(long id, String owner, Instant now) {
        return jdbcTemplate.update("UPDATE outbox_event SET state = 'SENT', sent_at = ?, last_result = NULL,"
                + " attempt_count = attempt_count + 1, lease_owner = NULL, lease_until = NULL" + OWNED,
                utc(now), id, owner);
    }

    /** 다시 보내도 같은 결과이므로 격리한다. */
    public int park(long id, String owner, String result) {
        return jdbcTemplate.update("UPDATE outbox_event SET state = 'PARKED', last_result = ?,"
                + " attempt_count = attempt_count + 1, lease_owner = NULL, lease_until = NULL" + OWNED,
                result, id, owner);
    }

    /** 실패를 세고 다음 시각에 다시 보낸다. */
    public int reschedule(long id, String owner, String result, Instant nextAttemptAt) {
        return jdbcTemplate.update("UPDATE outbox_event SET next_attempt_at = ?, last_result = ?,"
                + " attempt_count = attempt_count + 1, lease_owner = NULL, lease_until = NULL" + OWNED,
                utc(nextAttemptAt), result, id, owner);
    }

    /** 보내지 않은 이벤트의 선점만 푼다. 시각과 횟수는 바꾸지 않는다. */
    public int release(List<Long> ids, String owner) {
        if (ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>(ids);
        args.add(owner);
        return jdbcTemplate.update("UPDATE outbox_event SET lease_owner = NULL, lease_until = NULL"
                + " WHERE id IN (" + placeholders + ") AND state = 'PENDING' AND lease_owner = ?", args.toArray());
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    /** 그 결제의 마지막 순번. 이벤트가 없으면 0. 잠그지 않으므로 호출자가 결제 행을 잠그고 있어야 한다. */
    public int lastSequence(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT COALESCE(MAX(sequence), 0) FROM outbox_event WHERE payment_id = ?",
                Integer.class, paymentId);
    }

    /** 운영자가 보는 이벤트 한 행. lastResult와 sentAt은 없으면 null이다. */
    public record EventRow(long id, String eventId, long paymentId, int sequence, String eventType, String state,
            int attemptCount, String lastResult, Instant createdAt, Instant sentAt) {
    }

    /** 행을 잠그고 읽는다. 호출자의 트랜잭션이 끝날 때까지 선점과 결과 기록이 이 행을 바꾸지 못한다. */
    public Optional<EventRow> findForUpdate(long id) {
        return jdbcTemplate.query("SELECT id, event_id, payment_id, sequence, event_type, state, attempt_count,"
                + " last_result, created_at, sent_at FROM outbox_event WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new EventRow(rs.getLong("id"), rs.getString("event_id"), rs.getLong("payment_id"),
                        rs.getInt("sequence"), rs.getString("event_type"), rs.getString("state"),
                        rs.getInt("attempt_count"), rs.getString("last_result"),
                        instant(rs.getObject("created_at", LocalDateTime.class)),
                        instant(rs.getObject("sent_at", LocalDateTime.class))),
                id).stream().findFirst();
    }

    /**
     * 바로 보낼 수 있는 PENDING으로 돌린다. 횟수를 0으로 되돌려 백오프가 처음부터 시작하고, 선점을 지워 옛 작업자의
     * 결과가 무시되게 한다. 호출자가 {@link #findForUpdate}로 잠그고 상태를 확인해야 한다.
     */
    public void requeue(long id, Instant now) {
        jdbcTemplate.update("UPDATE outbox_event SET state = 'PENDING', next_attempt_at = ?, attempt_count = 0,"
                + " lease_owner = NULL, lease_until = NULL, sent_at = NULL WHERE id = ?", utc(now), id);
    }

    /**
     * 보내지 못한 이벤트의 상태별 수.
     *
     * @param oldestPendingAt 가장 오래된 PENDING의 만든 시각(UTC). 없으면 null
     */
    public record Backlog(long pending, long parked, LocalDateTime oldestPendingAt) {
    }

    /** @param reader 집계에 쓸 JdbcTemplate. 업무 쿼리와 다른 쿼리 제한 시간을 둘 수 있게 받는다 */
    public Backlog backlog(JdbcTemplate reader) {
        return reader.queryForObject("SELECT COALESCE(SUM(state = 'PENDING'), 0),"
                + " COALESCE(SUM(state = 'PARKED'), 0), MIN(CASE WHEN state = 'PENDING' THEN created_at END)"
                + " FROM outbox_event WHERE state IN ('PENDING', 'PARKED')",
                (rs, rowNum) -> new Backlog(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class)));
    }

    private static Instant instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    /** 바로 보낼 수 있는 PENDING 행을 넣는다. */
    public void insert(NewEvent event) {
        LocalDateTime now = utc(event.createdAt());
        jdbcTemplate.update("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                + " payload, state, attempt_count, next_attempt_at, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                event.eventId(), event.paymentId(), event.sequence(), event.eventType(), event.cancelId(),
                event.payload(), now, now);
    }
}
