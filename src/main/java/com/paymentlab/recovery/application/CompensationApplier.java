package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.application.AttemptMetrics;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 보상 취소 전송 결과 반영(짧은 TX, 설계 5.7). 전송 직전과 같은 검사를 다시 한다(Attempt는 SENDING·UNKNOWN 허용).
 * 미확정이면 다시 보내지 않고 같은 Attempt의 조회 작업으로 넘긴다. 작업 유형별 유일 제약 때문에 SEND 작업을 DONE으로
 * 닫고 조회 작업을 새로 만들며, Attempt 변경까지 한 트랜잭션이다. 새 Attempt는 여기서 만들지 않는다.
 */
@Component
class CompensationApplier {

    private static final Logger log = LoggerFactory.getLogger(CompensationApplier.class);

    private static final Duration FIRST_CHECK_DELAY = Duration.ofSeconds(5);

    private final RecoveryLocker locker;
    private final CompensationSendGuard guard;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final Clock clock;
    private final AttemptMetrics metrics;

    CompensationApplier(RecoveryLocker locker, CompensationSendGuard guard, AttemptResultApplier applier,
            RecoveryScheduling recovery, Clock clock, AttemptMetrics metrics) {
        this.locker = locker;
        this.guard = guard;
        this.applier = applier;
        this.recovery = recovery;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ApplyFailure> apply(ClaimedTask claimed, CompensationSend.Sent sent) {
        RecoveryLocker.Locked locked = locker.lock(claimed);
        Payment payment = locked.payment();
        PaymentLeg leg = locked.leg();
        PaymentAttempt attempt = locked.attempt();
        RecoveryTask task = locked.task();

        Optional<RecoveryGuard.Discard> discard = CompensationSendGuard.check(claimed, locked);
        if (discard.isEmpty() && guard.originalReference(claimed, locked).isEmpty()) {
            discard = Optional.of(RecoveryGuard.Discard.failure(ApplyFailure.REQUEST_MISMATCH));
        }
        if (discard.isPresent()) {
            RecoveryGuard.logDiscard(log, claimed.taskId(), claimed.attemptId(), discard.get());
            return discard.get().failure();
        }

        Instant now = clock.instant();
        switch (sent.result()) {
            case CancelResult.Canceled canceled -> {
                if (!matches(canceled.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                } else {
                    applier.compensated(payment, leg, attempt, canceled.cancelExtTxId(), now);
                    metrics.initial(payment, attempt, Operation.COMPENSATION_CANCEL, Result.APPROVED);
                    task.complete(now);
                }
            }
            case CancelResult.Rejected rejected -> {
                if (!matches(rejected.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                } else {
                    applier.compensationRejected(payment, leg, attempt, now);
                    metrics.initial(payment, attempt, Operation.COMPENSATION_CANCEL, Result.DECLINED);
                    parkRejected(task, payment.id(), attempt.id(), now);
                }
            }
            case CancelResult.Unknown ignored -> handOverToInquiry(payment, leg, attempt, task, now);
        }
        return Optional.empty();
    }

    /** 거절은 다시 보내지 않고 격리해 운영자가 대조하게 한다. 조회 경로의 거절도 같은 처리를 쓴다. */
    static void parkRejected(RecoveryTask task, long paymentId, long attemptId, Instant now) {
        task.park(RecoveryOutcome.COMPENSATION_REJECTED, now);
        RecoveryGuard.warnAfterCommit(log, "보상 취소가 거절되어 작업을 격리합니다", paymentId, attemptId);
    }

    private void amountMismatch(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        handOverToInquiry(payment, leg, attempt, task, now);
        RecoveryGuard.warnAfterCommit(log, "보상 취소 금액 불일치로 미확정을 유지합니다", payment.id(), attempt.id());
    }

    private void handOverToInquiry(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        Instant nextCheckAt = now.plus(FIRST_CHECK_DELAY);
        applier.cancelUnresolved(payment, leg, attempt, nextCheckAt, now);
        metrics.initial(payment, attempt, Operation.COMPENSATION_CANCEL, Result.UNKNOWN);
        task.complete(now);
        recovery.scheduleInquiry(attempt.id(), RecoveryScheduling.INQUIRE_CANCELLATION, nextCheckAt, now);
    }

    private static boolean matches(Money resultAmount, PaymentAttempt attempt) {
        return attempt.amount().equals(resultAmount);
    }
}
