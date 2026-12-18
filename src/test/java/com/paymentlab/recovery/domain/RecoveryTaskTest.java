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
    void scheduleAfterUnknownSetsNextRunAtAndKeepsRetryCount() {
        RecoveryTask task = task();
        task.reschedule(RecoveryOutcome.NOT_FOUND, NOW.plusSeconds(600), NOW.plusSeconds(30));
        task.scheduleAfterUnknown(NOW.plusSeconds(90), NOW.plusSeconds(60));
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(90));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(60));

        // 더 늦은 시각이어도 주어진 값 그대로 설정된다(Attempt next_check_at과 일치시키기 위함)
        task.scheduleAfterUnknown(NOW.plusSeconds(500), NOW.plusSeconds(61));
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
    void scheduleAfterUnknownReleasesLeaseAndKeepsRetryCount() {
        RecoveryTask task = task();
        task.claim("worker-1", NOW.plusSeconds(60), NOW.plusSeconds(30));
        task.reschedule(RecoveryOutcome.PENDING, NOW.plusSeconds(31), NOW.plusSeconds(30));
        task.claim("worker-2", NOW.plusSeconds(90), NOW.plusSeconds(32));
        task.scheduleAfterUnknown(NOW.plusSeconds(36), NOW.plusSeconds(33));
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(36));
        assertThat(task.retryCount()).isEqualTo(1);
    }

    @Test
    void claimRejectsInvalidOwner() {
        RecoveryTask ok = task();
        ok.claim("x".repeat(64), NOW.plusSeconds(60), NOW.plusSeconds(30));
        assertThat(ok.leaseOwner()).hasSize(64);

        for (String owner : new String[] {null, "", "  ", "x".repeat(65)}) {
            RecoveryTask task = task();
            assertThatThrownBy(() -> task.claim(owner, NOW.plusSeconds(60), NOW.plusSeconds(30)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertUntouched(task);
        }
    }

    private static void assertUntouched(RecoveryTask task) {
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.updatedAt()).isEqualTo(NOW);
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
    }

    @Test
    void claimAllowedWhenDueExactlyNowWithoutLease() {
        RecoveryTask task = task();
        Instant due = NOW.plusSeconds(30);
        task.claim("w", due.plusSeconds(10), due);
        assertThat(task.leaseOwner()).isEqualTo("w");
        assertThat(task.updatedAt()).isEqualTo(due);
    }

    @Test
    void claimRejectsFutureOrDoneTask() {
        RecoveryTask future = task();
        assertThatThrownBy(() -> future.claim("w", NOW.plusSeconds(60), NOW.plusSeconds(29)))
                .isInstanceOf(IllegalStateException.class);
        assertUntouched(future);

        RecoveryTask done = task();
        done.complete(NOW.plusSeconds(30));
        assertThatThrownBy(() -> done.claim("w", NOW.plusSeconds(90), NOW.plusSeconds(40)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(done.leaseOwner()).isNull();
    }

    @Test
    void claimRejectsLiveOrBoundaryLeaseButAllowsExpired() {
        Instant now = NOW.plusSeconds(30);
        RecoveryTask task = task();
        task.claim("a", now.plusSeconds(10), now);

        // 유효한 lease(미래)와 정확히 같은 경계는 거부
        assertThatThrownBy(() -> task.claim("b", now.plusSeconds(100), now.plusSeconds(5)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> task.claim("b", now.plusSeconds(100), now.plusSeconds(10)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(task.leaseOwner()).isEqualTo("a");
        assertThat(task.leaseUntil()).isEqualTo(now.plusSeconds(10));
        assertThat(task.updatedAt()).isEqualTo(now);

        // 만료 이후(lease_until < now)는 재선점 허용
        task.claim("b", now.plusSeconds(100), now.plusSeconds(11));
        assertThat(task.leaseOwner()).isEqualTo("b");
        assertThat(task.leaseUntil()).isEqualTo(now.plusSeconds(100));
    }

    @Test
    void claimRejectsNonFutureLeaseUntil() {
        Instant now = NOW.plusSeconds(30);
        RecoveryTask equal = task();
        assertThatThrownBy(() -> equal.claim("w", now, now)).isInstanceOf(IllegalArgumentException.class);
        assertUntouched(equal);
        RecoveryTask past = task();
        assertThatThrownBy(() -> past.claim("w", now.minusSeconds(1), now))
                .isInstanceOf(IllegalArgumentException.class);
        assertUntouched(past);
    }

    @Test
    void markAlertedRecordsFirstTimeOnly() {
        RecoveryTask task = task();
        assertThat(task.markAlerted(NOW.plusSeconds(5))).isTrue();
        assertThat(task.alertedAt()).isEqualTo(NOW.plusSeconds(5));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(5));

        assertThat(task.markAlerted(NOW.plusSeconds(9))).isFalse();
        assertThat(task.alertedAt()).isEqualTo(NOW.plusSeconds(5));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(5));
    }

    @Test
    void markAlertedRejectedWhenDone() {
        RecoveryTask task = task();
        task.complete(NOW.plusSeconds(30));
        assertThatThrownBy(() -> task.markAlerted(NOW.plusSeconds(31))).isInstanceOf(IllegalStateException.class);
        assertThat(task.alertedAt()).isNull();
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void nullTimesRejectedBeforeAnyChange() {
        Instant now = NOW.plusSeconds(30);
        RecoveryTask task = task();
        task.claim("w", now.plusSeconds(10), now);
        task.reschedule(RecoveryOutcome.NOT_FOUND, now.plusSeconds(5), now);
        task.claim("w2", now.plusSeconds(100), now.plusSeconds(5));

        assertThatThrownBy(() -> task.claim("w3", now.plusSeconds(200), null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.claim("w3", null, now.plusSeconds(200))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.complete(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.reschedule(RecoveryOutcome.NOT_FOUND, now, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.scheduleAfterUnknown(now, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.scheduleAfterUnknown(null, now)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> task.markAlerted(null)).isInstanceOf(NullPointerException.class);

        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.leaseOwner()).isEqualTo("w2");
        assertThat(task.leaseUntil()).isEqualTo(now.plusSeconds(100));
        assertThat(task.nextRunAt()).isEqualTo(now.plusSeconds(5));
        assertThat(task.updatedAt()).isEqualTo(now.plusSeconds(5));
        assertThat(task.alertedAt()).isNull();
    }
}
