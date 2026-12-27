package com.paymentlab.recovery.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

    private static RecoveryTask claimed() {
        RecoveryTask task = task();
        task.claim("w", NOW.plusSeconds(100), NOW.plusSeconds(30));
        return task;
    }

    @Test
    void inquireCancellationUsesCancelTaskType() {
        RecoveryTask task = RecoveryTask.inquireCancellation(9L, NOW.plusSeconds(5), NOW);
        assertThat(task.taskType()).isEqualTo(RecoveryTask.INQUIRE_CANCELLATION).isEqualTo("INQUIRE_CANCELLATION");
        assertThat(task.attemptId()).isEqualTo(9L);
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(task.applyFailureCount()).isZero();
        assertThat(task.lastFailure()).isNull();
        assertThat(task.parkedAt()).isNull();
    }

    @Test
    void applyFailureReschedulesUntilLimitThenParks() {
        RecoveryTask task = claimed();
        task.reschedule(RecoveryOutcome.PENDING, NOW.plusSeconds(31), NOW.plusSeconds(30));
        assertThat(task.retryCount()).isEqualTo(1);
        task.claim("w", NOW.plusSeconds(100), NOW.plusSeconds(31));

        Instant t1 = NOW.plusSeconds(40);
        assertThat(task.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(50), t1)).isFalse();
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(task.applyFailureCount()).isEqualTo(1);
        assertThat(task.lastFailure()).isEqualTo(ApplyFailure.APPLY_ROLLBACK);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(50));
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.updatedAt()).isEqualTo(t1);

        task.claim("w", NOW.plusSeconds(200), NOW.plusSeconds(50));
        Instant t2 = NOW.plusSeconds(60);
        assertThat(task.recordApplyFailure(ApplyFailure.INQUIRY_EXCEPTION, 3, NOW.plusSeconds(70), t2)).isFalse();
        assertThat(task.applyFailureCount()).isEqualTo(2);
        assertThat(task.lastFailure()).isEqualTo(ApplyFailure.INQUIRY_EXCEPTION);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(70));
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.parkedAt()).isNull();

        task.claim("w", NOW.plusSeconds(300), NOW.plusSeconds(70));
        Instant t3 = NOW.plusSeconds(80);
        assertThat(task.recordApplyFailure(ApplyFailure.REQUEST_MISMATCH, 3, NOW.plusSeconds(90), t3)).isTrue();
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PARKED);
        assertThat(task.applyFailureCount()).isEqualTo(3);
        assertThat(task.lastFailure()).isEqualTo(ApplyFailure.REQUEST_MISMATCH);
        assertThat(task.parkedAt()).isEqualTo(t3);
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.updatedAt()).isEqualTo(t3);
    }

    @Test
    void recordApplyFailureRequiresPending() {
        RecoveryTask task = claimed();
        task.complete(NOW.plusSeconds(40));
        assertThatThrownBy(() -> task.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(task.applyFailureCount()).isZero();
        assertThat(task.lastFailure()).isNull();
    }

    @Test
    void completeAndRescheduleResetFailureCount() {
        RecoveryTask task = claimed();
        task.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(40), NOW.plusSeconds(35));
        assertThat(task.applyFailureCount()).isEqualTo(1);
        task.claim("w", NOW.plusSeconds(200), NOW.plusSeconds(40));
        task.reschedule(RecoveryOutcome.PENDING, NOW.plusSeconds(60), NOW.plusSeconds(41));
        assertThat(task.applyFailureCount()).isZero();

        task.claim("w", NOW.plusSeconds(200), NOW.plusSeconds(60));
        task.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(70), NOW.plusSeconds(61));
        task.claim("w", NOW.plusSeconds(200), NOW.plusSeconds(70));
        task.complete(NOW.plusSeconds(71));
        assertThat(task.applyFailureCount()).isZero();
        assertThat(task.state()).isEqualTo(RecoveryTaskState.DONE);
    }

    @Test
    void scheduleAfterUnknownKeepsFailureCount() {
        RecoveryTask task = claimed();
        task.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(40), NOW.plusSeconds(35));
        task.scheduleAfterUnknown(NOW.plusSeconds(90), NOW.plusSeconds(45));
        assertThat(task.applyFailureCount()).isEqualTo(1);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(90));
    }

    private static RecoveryTask parked() {
        RecoveryTask task = claimed();
        task.recordApplyFailure(ApplyFailure.MEMBERSHIP_MISMATCH, 1, NOW.plusSeconds(50), NOW.plusSeconds(40));
        return task;
    }

    @Test
    void parkedIsNotClaimable() {
        RecoveryTask task = parked();
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PARKED);
        assertThatThrownBy(() -> task.claim("w2", NOW.plusSeconds(300), NOW.plusSeconds(100)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(task.leaseOwner()).isNull();
    }

    @Test
    void completeFromParkedKeepsHistory() {
        RecoveryTask task = parked();
        Instant parkedAt = task.parkedAt();
        Instant t = NOW.plusSeconds(500);
        task.completeFromParked(t);
        assertThat(task.state()).isEqualTo(RecoveryTaskState.DONE);
        assertThat(task.applyFailureCount()).isZero();
        assertThat(task.parkedAt()).isEqualTo(parkedAt);
        assertThat(task.lastFailure()).isEqualTo(ApplyFailure.MEMBERSHIP_MISMATCH);
        assertThat(task.updatedAt()).isEqualTo(t);

        assertThatThrownBy(() -> task().completeFromParked(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void retryNowFromParkedAndPending() {
        RecoveryTask task = parked();
        Instant t = NOW.plusSeconds(500);
        RecoveryTask.RetryResult fromParked = task.retryNow(t);
        assertThat(fromParked.before()).isEqualTo(RecoveryTaskState.PARKED);
        assertThat(fromParked.changed()).isTrue();
        assertThat(task.state()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(task.applyFailureCount()).isZero();
        assertThat(task.parkedAt()).isNull();
        assertThat(task.nextRunAt()).isEqualTo(t);
        assertThat(task.updatedAt()).isEqualTo(t);

        // 이미 next_run_at이 now인 PENDING은 아무것도 바꾸지 않는다
        RecoveryTask.RetryResult again = task.retryNow(t);
        assertThat(again.before()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(again.changed()).isFalse();
        assertThat(task.updatedAt()).isEqualTo(t);

        // lease 없는 미래 PENDING
        RecoveryTask future = task();
        Instant now = NOW.plusSeconds(1);
        RecoveryTask.RetryResult pending = future.retryNow(now);
        assertThat(pending.before()).isEqualTo(RecoveryTaskState.PENDING);
        assertThat(pending.changed()).isTrue();
        assertThat(future.nextRunAt()).isEqualTo(now);

        // 만료된 lease가 있는 PENDING
        RecoveryTask expired = claimed();
        Instant later = NOW.plusSeconds(500);
        assertThat(expired.retryNow(later).changed()).isTrue();
        assertThat(expired.nextRunAt()).isEqualTo(later);
    }

    @Test
    void retryNowRejectsLeasedAndDone() {
        RecoveryTask leased = claimed();
        Instant before = leased.nextRunAt();
        assertThatThrownBy(() -> leased.retryNow(NOW.plusSeconds(50))).isInstanceOf(IllegalStateException.class);
        assertThat(leased.nextRunAt()).isEqualTo(before);
        assertThat(leased.leaseOwner()).isEqualTo("w");

        RecoveryTask done = claimed();
        done.complete(NOW.plusSeconds(40));
        assertThatThrownBy(() -> done.retryNow(NOW.plusSeconds(50))).isInstanceOf(IllegalStateException.class);
        assertThat(done.state()).isEqualTo(RecoveryTaskState.DONE);
    }

    @Test
    void parkRecordsOutcomeAndTime() {
        RecoveryTask task = claimed();
        Instant at = NOW.plusSeconds(40);

        task.park(RecoveryOutcome.COMPENSATION_REJECTED, at);

        assertThat(task.state()).isEqualTo(RecoveryTaskState.PARKED);
        assertThat(task.lastOutcome()).isEqualTo(RecoveryOutcome.COMPENSATION_REJECTED);
        assertThat(task.parkedAt()).isEqualTo(at);
        assertThat(task.updatedAt()).isEqualTo(at);
        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThatThrownBy(() -> task.park(RecoveryOutcome.COMPENSATION_EXHAUSTED, at))
                .isInstanceOf(IllegalStateException.class);
        assertThat(task.lastOutcome()).isEqualTo(RecoveryOutcome.COMPENSATION_REJECTED);
    }

    private static RecoveryTask afterThreeNoResponses() {
        RecoveryTask task = task();
        for (int i = 0; i < 3; i++) {
            task.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(60), NOW);
        }
        return task;
    }

    @ParameterizedTest
    @EnumSource(value = RecoveryOutcome.class, names = {"NOT_FOUND", "PENDING"})
    void answerAfterNoResponseRestartsRetryCount(RecoveryOutcome answer) {
        RecoveryTask task = afterThreeNoResponses();
        assertThat(task.retryCount()).isEqualTo(3);
        assertThat(task.retriesBefore(answer)).isZero();

        task.reschedule(answer, NOW.plusSeconds(15), NOW);

        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.lastOutcome()).isEqualTo(answer);
    }

    @ParameterizedTest
    @EnumSource(value = RecoveryOutcome.class,
            names = {"AMOUNT_MISMATCH", "CANCEL_CONFLICT", "INQUIRY_FAILED", "LEGACY_NOT_FOUND_FINAL", "NO_RESPONSE"})
    void amountMismatchAfterNoResponseKeepsCounting(RecoveryOutcome outcome) {
        RecoveryTask task = afterThreeNoResponses();
        assertThat(task.retriesBefore(outcome)).isEqualTo(3);

        task.reschedule(outcome, NOW.plusSeconds(300), NOW);

        assertThat(task.retryCount()).isEqualTo(4);
    }

    @Test
    void notFoundWithoutOutageKeepsCounting() {
        RecoveryTask task = task();
        for (int i = 0; i < 3; i++) {
            task.reschedule(RecoveryOutcome.NOT_FOUND, NOW.plusSeconds(60), NOW);
        }

        assertThat(task.retryCount()).isEqualTo(3);
    }

    private static RecoveryTask outageTask() {
        RecoveryTask task = task();
        task.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(600), NOW.plusSeconds(30));
        return task;
    }

    @Test
    void claimForProbeTakesLeaseBeforeDueTime() {
        RecoveryTask task = outageTask();

        task.claimForProbe("worker-1", NOW.plusSeconds(90), NOW.plusSeconds(60));

        assertThat(task.leaseOwner()).isEqualTo("worker-1");
        assertThat(task.leaseUntil()).isEqualTo(NOW.plusSeconds(90));
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(600));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(60));
    }

    @Test
    void claimForProbeRejectsTaskThatIsAlreadyDue() {
        RecoveryTask task = outageTask();

        for (Instant now : new Instant[] {NOW.plusSeconds(600), NOW.plusSeconds(601)}) {
            assertThatThrownBy(() -> task.claimForProbe("worker-1", now.plusSeconds(30), now))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(task.leaseOwner()).isNull();
            assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(30));
        }
    }

    @Test
    void claimForProbeRejectsOtherTasks() {
        Instant now = NOW.plusSeconds(60);
        Instant until = NOW.plusSeconds(90);

        RecoveryTask send = RecoveryTask.sendCompensationCancel(7L, NOW, NOW);
        send.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(600), NOW);
        RecoveryTask answered = task();
        answered.reschedule(RecoveryOutcome.NOT_FOUND, NOW.plusSeconds(600), NOW);
        RecoveryTask applyFailed = outageTask();
        applyFailed.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(600), NOW);
        RecoveryTask leased = outageTask();
        leased.claimForProbe("worker-1", until, now);
        RecoveryTask done = outageTask();
        done.complete(now);

        for (RecoveryTask task : new RecoveryTask[] {task(), send, answered, applyFailed, leased, done}) {
            assertThatThrownBy(() -> task.claimForProbe("worker-2", until, now))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void releaseProbeOnlyClearsLeaseAndStampsFailureTime() {
        RecoveryTask task = outageTask();
        task.claimForProbe("worker-1", NOW.plusSeconds(90), NOW.plusSeconds(60));

        task.releaseProbe(NOW.plusSeconds(62));

        assertThat(task.leaseOwner()).isNull();
        assertThat(task.leaseUntil()).isNull();
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(600));
        assertThat(task.lastOutcome()).isEqualTo(RecoveryOutcome.NO_RESPONSE);
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(62));
    }

    @Test
    void bringForwardMovesOnlyNextRunAndUpdatedAt() {
        RecoveryTask task = outageTask();

        task.bringForward(NOW.plusSeconds(60), NOW.plusSeconds(70));

        assertThat(task.nextRunAt()).isEqualTo(NOW.plusSeconds(70));
        assertThat(task.updatedAt()).isEqualTo(NOW.plusSeconds(70));
        assertThat(task.retryCount()).isEqualTo(1);
        assertThat(task.lastOutcome()).isEqualTo(RecoveryOutcome.NO_RESPONSE);
    }

    @Test
    void bringForwardRejectsOtherTasks() {
        Instant aliveAt = NOW.plusSeconds(60);
        Instant now = NOW.plusSeconds(70);

        RecoveryTask send = RecoveryTask.sendCompensationCancel(7L, NOW, NOW);
        send.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(600), NOW);
        RecoveryTask done = outageTask();
        done.complete(NOW);
        RecoveryTask answered = task();
        answered.reschedule(RecoveryOutcome.NOT_FOUND, NOW.plusSeconds(600), NOW);
        RecoveryTask leased = outageTask();
        leased.claimForProbe("worker-1", NOW.plusSeconds(200), NOW.plusSeconds(30));
        RecoveryTask applyFailed = outageTask();
        applyFailed.recordApplyFailure(ApplyFailure.APPLY_ROLLBACK, 3, NOW.plusSeconds(600), NOW);
        RecoveryTask dueNow = task();
        dueNow.reschedule(RecoveryOutcome.NO_RESPONSE, now, NOW);
        RecoveryTask overdue = task();
        overdue.reschedule(RecoveryOutcome.NO_RESPONSE, now.minusSeconds(1), NOW);
        RecoveryTask failedAtAliveAt = task();
        failedAtAliveAt.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(600), aliveAt);
        RecoveryTask failedLater = task();
        failedLater.reschedule(RecoveryOutcome.NO_RESPONSE, NOW.plusSeconds(600), aliveAt.plusSeconds(1));

        for (RecoveryTask task : new RecoveryTask[] {send, done, answered, leased, applyFailed, dueNow, overdue,
                failedAtAliveAt, failedLater}) {
            Instant nextRunAt = task.nextRunAt();
            Instant updatedAt = task.updatedAt();
            Instant leaseUntil = task.leaseUntil();
            assertThatThrownBy(() -> task.bringForward(aliveAt, now)).isInstanceOf(IllegalStateException.class);
            assertThat(task.nextRunAt()).isEqualTo(nextRunAt);
            assertThat(task.updatedAt()).isEqualTo(updatedAt);
            assertThat(task.leaseUntil()).isEqualTo(leaseUntil);
        }
    }
}
