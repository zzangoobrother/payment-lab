package com.paymentlab.recovery.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class RecoveryTaskTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static RecoveryTask task() {
        return RecoveryTask.inquireAuthorization(7L, NOW.plusSeconds(30), NOW);
    }

    @Test
    void newTaskIsPendingWithZeroRetries() {
        RecoveryTask task = task();
        assertThat(task.attemptId()).isEqualTo(7L);
        assertThat(task.taskType()).isEqualTo("INQUIRE_AUTHORIZATION");
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(task.retryCount()).isZero();
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(30));
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.createdAt()).isEqualTo(NOW);
    }

    @Test
    void rescheduleIncrementsRetryAndClearsLease() {
        RecoveryTask task = task();
        task.claim("worker-1", NOW.plusSeconds(60), NOW.plusSeconds(30));
        assertThat(task.leaseOwner()).isEqualTo("worker-1");
        assertThat(task.leaseUntil()).isEqualTo(NOW.plusSeconds(60));

        Instant later = NOW.plusSeconds(40);
        task.reschedule(RecoveryOutcome.INQUIRY_FAILED, NOW.plusSeconds(120), later);
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.lastOutcome()).isEqualTo(RecoveryOutcome.INQUIRY_FAILED);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(120));
        assertThat(task.updatedAt()).isEqualTo(later);
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
    }

    @Test
    void pullForwardSetsNextRunAtAndKeepsRetryCount() {
        RecoveryTask task = task();
        task.reschedule(RecoveryOutcome.NOT_FOUND, NOW.plusSeconds(600), NOW.plusSeconds(30));
        task.pullForward(NOW.plusSeconds(90), NOW.plusSeconds(60));
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(90));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(60));

        // 더 늦은 시각이어도 주어진 값 그대로 설정된다(Attempt next_check_at과 일치시키기 위함)
        task.pullForward(NOW.plusSeconds(500), NOW.plusSeconds(61));
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(500));
        assertThat(task.retryCount()).isEqualTo(1);
    }

    @Test
    void completeMakesTaskDoneAndClearsLease() {
        RecoveryTask task = task();
        task.claim("worker-1", NOW.plusSeconds(60), NOW.plusSeconds(30));
        task.complete(NOW.plusSeconds(35));
        assertThat(task.state()).isEqualTo(RecoveryTaskState.DONE);
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThatThrownBy(() -> task.reschedule(RecoveryOutcome.NOT_FOUND, NOW, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> task.claim("w", NOW, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void markAlertedRecordsTime() {
        RecoveryTask task = task();
        task.markAlerted(NOW.plusSeconds(5));
        assertThat(task.alertedAt()).isEqualTo(NOW.plusSeconds(5));
    }
}
