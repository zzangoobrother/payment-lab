package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.outbox.infrastructure.OutboxStore.ClaimedEvent;
import com.paymentlab.support.StatementLog;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.LongStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 이벤트 선점(Phase 6c 설계 5.6). O 번호는 설계 6.1의 검증 표다. */
@Import(StatementLog.class)
class OutboxClaimTest extends OutboxScenarios {

    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    OutboxStore store;
    @Autowired
    DataSource dataSource;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    private List<ClaimedEvent> claim(int limit) {
        return store.claim(UUID.randomUUID().toString(), testTime.now(), LEASE, limit);
    }

    private static List<Long> ids(List<ClaimedEvent> events) {
        return events.stream().map(ClaimedEvent::id).toList();
    }

    @Test
    void claimRecordsOwnerAndLeaseAndReturnsTheEvent() {
        long id = insertPaidEvent(1);

        List<ClaimedEvent> claimed = store.claim("owner-1", testTime.now(), LEASE, 10);

        assertThat(claimed).containsExactly(new ClaimedEvent(id, "E-1-1", 1, payload(1, 1), 0,
                testTime.now().plus(LEASE)));
        assertThat(row(id)).containsEntry("lease_owner", "owner-1").containsEntry("state", "PENDING")
                .containsEntry("lease_until", utc(testTime.now().plus(LEASE))).containsEntry("attempt_count", 0);
        // 기한이 남아 있으면 가져가지 않고, 지나면 가져간다
        assertThat(claim(10)).isEmpty();
        testTime.advance(LEASE);
        assertThat(claim(10)).isEmpty();
        testTime.advance(Duration.ofNanos(1_000));
        assertThat(ids(claim(10))).containsExactly(id);
    }

    @Test
    void eventsBeforeTheirTimeAreNotClaimed() {
        long id = insertPaidEvent(1);
        jdbcTemplate.update("UPDATE outbox_event SET next_attempt_at = ? WHERE id = ?",
                utc(testTime.now().plusSeconds(5)), id);

        assertThat(claim(10)).isEmpty();
        testTime.advance(Duration.ofSeconds(5));
        assertThat(ids(claim(10))).containsExactly(id);
    }

    /** O-5: 같은 이벤트를 둘이 선점하지 않고, 한 선점 기간에 한 결제는 한 건이다. */
    @Test
    void concurrentClaims() throws Exception {
        for (long payment = 1; payment <= 50; payment++) {
            insertPayment(payment);
            for (int sequence = 1; sequence <= 3; sequence++) {
                insertEvent(payment, sequence);
            }
        }
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            for (int sequence = 1; sequence <= 3; sequence++) {
                CyclicBarrier barrier = new CyclicBarrier(8);
                List<Future<List<ClaimedEvent>>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    String owner = "worker-" + sequence + "-" + i;
                    futures.add(executor.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return store.claim(owner, testTime.now(), LEASE, 10);
                    }));
                }
                List<ClaimedEvent> all = new ArrayList<>();
                for (Future<List<ClaimedEvent>> future : futures) {
                    all.addAll(future.get(30, TimeUnit.SECONDS));
                }

                int round = sequence;
                assertThat(ids(all)).doesNotHaveDuplicates().hasSize(50);
                assertThat(all).extracting(ClaimedEvent::paymentId).doesNotHaveDuplicates();
                assertThat(all).allSatisfy(event -> assertThat(event.eventId()).endsWith("-" + round));
                for (ClaimedEvent event : all) {
                    jdbcTemplate.update("UPDATE outbox_event SET state = 'SENT', sent_at = ?, lease_owner = NULL,"
                            + " lease_until = NULL WHERE id = ?", utc(testTime.now()), event.id());
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** O-8: 앞 이벤트가 격리된 결제의 뒤 이벤트가 앞자리를 채워도 다른 결제가 나간다. */
    @Test
    void blockedEventsDoNotStarveOthers() {
        for (long payment = 1; payment <= 25; payment++) {
            long first = insertPaidEvent(payment);
            insertEvent(payment, 2);
            jdbcTemplate.update("UPDATE outbox_event SET state = 'PARKED' WHERE id = ?", first);
        }
        testTime.advance(Duration.ofSeconds(1));
        List<Long> healthy = LongStream.rangeClosed(101, 112).map(this::insertPaidEvent).boxed().toList();

        assertThat(ids(claim(10))).containsExactlyElementsOf(healthy.subList(0, 10));
        assertThat(ids(claim(10))).containsExactlyElementsOf(healthy.subList(10, 12));
        assertThat(claim(10)).isEmpty();
    }

    @Test
    void lockedRowsAreSkipped() throws SQLException {
        List<Long> inserted = LongStream.rangeClosed(1, 15).map(this::insertPaidEvent).boxed().toList();
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lock = other
                    .prepareStatement("SELECT id FROM outbox_event WHERE id = ? FOR UPDATE")) {
                for (long id : inserted.subList(0, 10)) {
                    lock.setLong(1, id);
                    lock.executeQuery().close();
                }
                // 잠금을 기다리면 50초 뒤에야 끝난다
                long started = System.nanoTime();

                assertThat(ids(claim(10))).containsExactlyElementsOf(inserted.subList(10, 15));

                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }
    }

    /** 밀린 1만 건(결제 5천 × 2)에서도 선점이 인덱스를 쓴다. */
    @Test
    void usesIndex() {
        int payments = 5_000;
        LocalDateTime now = utc(testTime.now());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.batchUpdate("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency,"
                    + " status, version, created_at, updated_at) VALUES (?, ?, 'ONLINE', 1, 100, 'KRW', 'PAID', 0, ?, ?)",
                    LongStream.rangeClosed(1, payments)
                            .mapToObj(i -> new Object[] {i, "O-" + i, now, now}).toList());
            jdbcTemplate.batchUpdate("INSERT INTO payment_cancel (id, payment_id, card_amount, point_amount, status,"
                    + " created_at, completed_at) VALUES (?, ?, 1, 0, 'COMPLETED', ?, ?)",
                    LongStream.rangeClosed(1, payments).mapToObj(i -> new Object[] {i, i, now, now}).toList());
            jdbcTemplate.batchUpdate("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                    + " payload, state, attempt_count, next_attempt_at, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, '{}', 'PENDING', 0, ?, ?)",
                    LongStream.range(0, payments * 2L).mapToObj(i -> {
                        long payment = i / 2 + 1;
                        boolean cancel = i % 2 == 1;
                        return new Object[] {"E-" + i, payment, cancel ? 2 : 1,
                                cancel ? "PAYMENT_CANCELED" : "PAYMENT_PAID", cancel ? payment : null, now, now};
                    }).toList());
        });
        jdbcTemplate.execute("ANALYZE TABLE outbox_event");
        assertThat(countState("PENDING")).isEqualTo(10_000);

        List<ClaimedEvent> claimed = new ArrayList<>();
        List<String> sqls = statements.capture(() -> claimed.addAll(claim(10)));

        assertThat(claimed).hasSize(10);
        String candidates = sqls.stream().filter(sql -> sql.contains("ORDER BY")).findFirst().orElseThrow();
        Object[] args = {now, now, now, now, now, 0L, 10};
        List<String> plan = explain(candidates, args);
        assertThat(plan).anySatisfy(line -> assertThat(line).startsWith("e ").contains("idx_outbox_event_due"))
                .anySatisfy(line -> assertThat(line).startsWith("p ").contains("uk_outbox_event_sequence"))
                .noneSatisfy(line -> assertThat(line).contains(" ALL "));

        // LIMIT까지만 읽는지 실제로 실행해, 밀린 1만 건 가운데 인덱스에서 읽은 행 수를 본다
        String analyzed = jdbcTemplate.queryForObject("EXPLAIN ANALYZE " + candidates, String.class, args);
        Matcher scan = Pattern.compile("on e using idx_outbox_event_due .*\\(actual time=\\S+ rows=(\\d+)")
                .matcher(analyzed);
        assertThat(scan.find()).as(analyzed).isTrue();
        assertThat(Integer.parseInt(scan.group(1))).as(analyzed).isLessThan(100);

        String lock = sqls.stream().filter(sql -> sql.contains("SKIP LOCKED")).findFirst().orElseThrow();
        // 선점한 행은 조건에 걸리지 않아 계획이 나오지 않으므로 선점하지 않은 행으로 본다
        long waiting = jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM outbox_event WHERE sequence = 1 AND lease_owner IS NULL", Long.class);
        List<String> lockPlan = explain(lock, waiting, now, now);
        assertThat(lockPlan).anySatisfy(line -> assertThat(line).startsWith("e ").contains("PRIMARY"))
                .noneSatisfy(line -> assertThat(line).contains(" ALL "));
    }

    /** 보낸 이벤트가 1만 건 쌓여도 적체 집계는 보내지 못한 것만 인덱스 범위로 읽는다. */
    @Test
    void backlogUsesIndexWhenSentEventsPileUp() {
        int payments = 5_000;
        LocalDateTime now = utc(testTime.now());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.batchUpdate("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency,"
                    + " status, version, created_at, updated_at) VALUES (?, ?, 'ONLINE', 1, 100, 'KRW', 'PAID', 0, ?, ?)",
                    LongStream.rangeClosed(1, payments)
                            .mapToObj(i -> new Object[] {i, "O-" + i, now, now}).toList());
            jdbcTemplate.batchUpdate("INSERT INTO payment_cancel (id, payment_id, card_amount, point_amount, status,"
                    + " created_at, completed_at) VALUES (?, ?, 1, 0, 'COMPLETED', ?, ?)",
                    LongStream.rangeClosed(1, payments).mapToObj(i -> new Object[] {i, i, now, now}).toList());
            jdbcTemplate.batchUpdate("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                    + " payload, state, attempt_count, next_attempt_at, created_at, sent_at)"
                    + " VALUES (?, ?, ?, ?, ?, '{}', 'SENT', 1, ?, ?, ?)",
                    LongStream.range(0, payments * 2L).mapToObj(i -> {
                        long payment = i / 2 + 1;
                        boolean cancel = i % 2 == 1;
                        return new Object[] {"E-" + i, payment, cancel ? 2 : 1,
                                cancel ? "PAYMENT_CANCELED" : "PAYMENT_PAID", cancel ? payment : null, now, now, now};
                    }).toList());
            // 마지막 결제 다섯 건의 취소 이벤트만 아직 보내지 못했다
            jdbcTemplate.update("UPDATE outbox_event SET state = 'PENDING', sent_at = NULL"
                    + " WHERE sequence = 2 AND payment_id > ?", payments - 5);
            jdbcTemplate.update("UPDATE outbox_event SET state = 'PARKED', sent_at = NULL"
                    + " WHERE sequence = 2 AND payment_id = ?", payments - 5);
        });
        jdbcTemplate.execute("ANALYZE TABLE outbox_event");
        assertThat(countState("SENT")).isEqualTo(9_994);

        List<OutboxStore.Backlog> backlog = new ArrayList<>();
        List<String> sqls = statements.capture(() -> backlog.add(store.backlog(jdbcTemplate)));

        assertThat(backlog).containsExactly(new OutboxStore.Backlog(5, 1, now));
        String sql = sqls.stream().filter(s -> s.contains("MIN(CASE")).findFirst().orElseThrow();
        assertThat(explain(sql)).singleElement().asString()
                .contains("range", "idx_outbox_event_due").doesNotContain(" ALL ");
    }

    private List<String> explain(String sql, Object... args) {
        return jdbcTemplate.query("EXPLAIN FORMAT=TRADITIONAL " + sql,
                (rs, rowNum) -> String.join(" ", rs.getString("table"), rs.getString("type"), rs.getString("key"),
                        rs.getString("rows"), rs.getString("Extra")),
                args);
    }
}
