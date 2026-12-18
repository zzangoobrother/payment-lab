package com.paymentlab.recovery.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class RecoveryTaskRepositoryTest extends IntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:10:00Z");

    @Autowired
    private RecoveryTaskRepository tasks;

    @Autowired
    private TransactionTemplate tx;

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
            leased.claim("w", NOW.plusSeconds(60), NOW);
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
            expired.claim("w", NOW.minusSeconds(1), NOW);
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
}
