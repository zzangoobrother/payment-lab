package com.paymentlab.recovery.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class RecoveryTaskRepositoryTest extends IntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:10:00Z");

    @Autowired
    private RecoveryTaskRepository tasks;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private PlatformTransactionManager txManager;

    @BeforeEach
    void chain() {
        jdbcTemplate.update("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status,"
                + " version, created_at, updated_at) VALUES (1, 'o-1', 'APP', 1, 900, 'KRW', 'UNKNOWN', 0, NOW(6), NOW(6))");
        jdbcTemplate.update("INSERT INTO payment_leg (id, payment_id, method, amount, status, version)"
                + " VALUES (1, 1, 'CARD', 900, 'UNKNOWN', 0)");
        for (int i = 1; i <= 4; i++) {
            jdbcTemplate.update("INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider,"
                    + " merchant_request_id, amount, status, next_check_at, version, created_at, updated_at)"
                    + " VALUES (?, 1, 'AUTHORIZE', ?, 'A', ?, 100, 'UNKNOWN', NOW(6), 0, NOW(6), NOW(6))",
                    i, i, "mr-" + i);
        }
    }

    @Test
    void claimNextDueSkipsFutureLeasedAndDoneTasks() {
        tx.executeWithoutResult(s -> {
            tasks.save(RecoveryTask.inquireAuthorization(1L, NOW.plusSeconds(600), NOW)); // 미래
            RecoveryTask leased = RecoveryTask.inquireAuthorization(2L, NOW.minusSeconds(100), NOW);
            leased.claim("w", NOW.plusSeconds(60), NOW.minusSeconds(50));
            tasks.save(leased);
            RecoveryTask done = RecoveryTask.inquireAuthorization(3L, NOW.minusSeconds(100), NOW);
            done.complete(NOW);
            tasks.save(done);
            tasks.save(RecoveryTask.inquireAuthorization(4L, NOW.minusSeconds(10), NOW));
        });

        Long claimedAttempt = tx.execute(s -> tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null));
        assertThat(claimedAttempt).isEqualTo(4L);

        Optional<RecoveryTask> found = tasks.findByAttemptIdAndTaskType(4L, "INQUIRE_AUTHORIZATION");
        assertThat(found).isPresent();
    }

    @Test
    void claimNextDueExcludingSkipsExcludedIdsAndKeepsOrder() {
        tx.executeWithoutResult(s -> {
            tasks.save(RecoveryTask.inquireAuthorization(1L, NOW.minusSeconds(30), NOW));
            tasks.save(RecoveryTask.inquireAuthorization(2L, NOW.minusSeconds(20), NOW));
            tasks.save(RecoveryTask.inquireAuthorization(3L, NOW.minusSeconds(10), NOW));
        });
        long firstId = tasks.findByAttemptIdAndTaskType(1L, "INQUIRE_AUTHORIZATION").orElseThrow().id();
        long secondId = tasks.findByAttemptIdAndTaskType(2L, "INQUIRE_AUTHORIZATION").orElseThrow().id();

        Long next = tx.execute(s -> tasks.claimNextDueExcluding(NOW, List.of(firstId))
                .map(RecoveryTask::attemptId).orElse(null));
        Long afterTwo = tx.execute(s -> tasks.claimNextDueExcluding(NOW, List.of(firstId, secondId))
                .map(RecoveryTask::attemptId).orElse(null));

        assertThat(next).as("제외한 가장 이른 작업 다음 순서").isEqualTo(2L);
        assertThat(afterTwo).isEqualTo(3L);
    }

    @Test
    void claimNextDueReturnsEmptyWhenNothingDue() {
        tx.executeWithoutResult(s ->
                tasks.save(RecoveryTask.inquireAuthorization(1L, NOW.plusSeconds(1), NOW)));
        Optional<RecoveryTask> claimed = tx.execute(s -> tasks.claimNextDue(NOW));
        assertThat(claimed).isEmpty();
    }

    @Test
    void claimNextDueReclaimsExpiredLease() {
        tx.executeWithoutResult(s -> {
            RecoveryTask expired = RecoveryTask.inquireAuthorization(1L, NOW.minusSeconds(100), NOW);
            // 정상 경로로 미래 만료 시각을 지정해 선점한 뒤, 조회 기준 시각을 만료 이후로 옮긴다
            expired.claim("w", NOW.minusSeconds(40), NOW.minusSeconds(50));
            tasks.save(expired);
        });
        Long claimed = tx.execute(s -> tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null));
        assertThat(claimed).isEqualTo(1L);
    }

    @Test
    void claimNextDueOrdersTiesById() {
        Instant due = NOW.minusSeconds(10);
        tx.executeWithoutResult(s -> {
            tasks.save(RecoveryTask.inquireAuthorization(3L, due, NOW));
            tasks.save(RecoveryTask.inquireAuthorization(2L, due, NOW));
            tasks.save(RecoveryTask.inquireAuthorization(1L, due, NOW));
        });
        // 저장 순서(= id 오름차순)대로 attempt 3, 2, 1이 잡혀야 한다
        Long first = tx.execute(s -> tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null));
        assertThat(first).isEqualTo(3L);
    }

    /** 다른 트랜잭션이 행 잠금을 쥐고 있어도 기다리지 않고 다음 작업을 가져와야 한다(실제 MySQL). */
    @Test
    void claimNextDueSkipsRowLockedByAnotherTransaction() throws Exception {
        Instant due = NOW.minusSeconds(10);
        tx.executeWithoutResult(s -> {
            tasks.save(RecoveryTask.inquireAuthorization(1L, due, NOW));
            tasks.save(RecoveryTask.inquireAuthorization(2L, due.plusSeconds(1), NOW));
        });
        TransactionTemplate readCommitted = new TransactionTemplate(txManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        CountDownLatch aLocked = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> a = pool.submit(() -> readCommitted.execute(s -> {
                Long attemptId = tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null);
                aLocked.countDown();
                try {
                    releaseA.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return attemptId;
            }));
            assertThat(aLocked.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Long> b = pool.submit(() -> readCommitted.execute(
                    s -> tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null)));
            // A가 잠금을 쥔 채여도 B는 대기하지 않고 두 번째 작업을 받는다
            assertThat(b.get(5, TimeUnit.SECONDS)).isEqualTo(2L);

            releaseA.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(1L);
        } finally {
            releaseA.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        // A가 변경 없이 커밋했으므로 첫 작업을 다시 잡을 수 있다
        Long c = readCommitted.execute(s -> tasks.claimNextDue(NOW).map(RecoveryTask::attemptId).orElse(null));
        assertThat(c).isEqualTo(1L);
    }
}
