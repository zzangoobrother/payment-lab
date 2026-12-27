package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.application.AttemptMetrics;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.domain.GatewayContract;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 조회 결과 반영(짧은 TX). Payment -> Leg -> Attempt -> 작업 순서로 잠근 뒤, 선점이 아직 유효하고 상태가 맞을 때만
 * 설계 5.4의 결과 표대로 반영한다. 하나라도 다르면 아무것도 쓰지 않고 돌아간다.
 * AttemptResultApplier가 던지는 예외는 호출 트랜잭션을 rollback-only로 만들므로, 모든 검사를 호출 전에 끝낸다.
 * 이 클래스는 TX2 전용 RecoveryTaskService를 쓰지 않는다. 그 경로는 version·lease_owner를 검사하지 않는다.
 */
@Component
public class RecoveryApplier {

    private static final Logger log = LoggerFactory.getLogger(RecoveryApplier.class);

    /** 승인 조회 결과를 반영할 수 있는 Payment·Leg 상태. */
    private static final Set<PaymentStatus> OPEN_PAYMENT = Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN);
    private static final Set<LegStatus> OPEN_LEG = Set.of(LegStatus.PROCESSING, LegStatus.UNKNOWN);

    private final RecoveryLocker locker;
    private final AttemptResultApplier applier;
    private final RecoveryBackoff backoff;
    private final Clock clock;
    private final AttemptMetrics metrics;

    public RecoveryApplier(RecoveryLocker locker, AttemptResultApplier applier, RecoveryBackoff backoff, Clock clock,
            AttemptMetrics metrics) {
        this.locker = locker;
        this.applier = applier;
        this.backoff = backoff;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ApplyFailure> apply(ClaimedTask claimed, InquiryResult result) {
        RecoveryLocker.Locked locked = locker.lock(claimed);
        Payment payment = locked.payment();
        PaymentLeg leg = locked.leg();
        PaymentAttempt attempt = locked.attempt();
        RecoveryTask task = locked.task();

        Optional<RecoveryGuard.Discard> discard = RecoveryGuard.check(claimed, payment, leg, attempt, task,
                OPEN_PAYMENT, OPEN_LEG);
        if (discard.isPresent()) {
            RecoveryGuard.logDiscard(log, claimed.taskId(), claimed.attemptId(), discard.get());
            return discard.get().failure();
        }

        Instant now = clock.instant();
        // 정찰이 응답을 받지 못하면 그 거래의 조회 간격을 바꾸지 않는다(설계 5.3)
        if (claimed.probe() && result instanceof InquiryResult.Failed failed
                && failed.kind() == InquiryFailure.NO_RESPONSE) {
            task.releaseProbe(now);
            return Optional.empty();
        }
        switch (result) {
            case InquiryResult.Approved approved -> {
                if (!approved.amount().equals(attempt.amount())) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                applier.approve(payment, leg, attempt, approved.extTxId(), now);
                metrics.recovered(payment, attempt, Operation.AUTHORIZE, Result.APPROVED, now);
                task.complete(now);
            }
            case InquiryResult.Declined declined -> {
                if (!declined.amount().equals(attempt.amount())) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                applier.decline(payment, leg, attempt, now);
                metrics.recovered(payment, attempt, Operation.AUTHORIZE, Result.DECLINED, now);
                task.complete(now);
            }
            case InquiryResult.NotFoundFinal ignored -> {
                if (attempt.gatewayContract() != GatewayContract.WINDOWED) {
                    // 유효 기한을 보장하지 못하는 계약에서는 확정 미처리로 보지 않는다
                    reschedule(RecoveryOutcome.LEGACY_NOT_FOUND_FINAL, payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                applier.notSent(payment, leg, attempt, now);
                metrics.recovered(payment, attempt, Operation.AUTHORIZE, Result.NOT_SENT, now);
                task.complete(now);
            }
            case InquiryResult.NotFound ignored ->
                    reschedule(RecoveryOutcome.NOT_FOUND, payment, leg, attempt, task, now);
            case InquiryResult.Pending ignored ->
                    reschedule(RecoveryOutcome.PENDING, payment, leg, attempt, task, now);
            case InquiryResult.Failed failed ->
                    reschedule(outcomeOf(failed.kind()), payment, leg, attempt, task, now);
        }
        return Optional.empty();
    }

    private void amountMismatch(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        RecoveryGuard.rescheduleWarnOnEntry(log, task, RecoveryOutcome.AMOUNT_MISMATCH,
                "조회 금액 불일치로 미확정을 유지합니다", payment.id(), attempt.id(),
                () -> reschedule(RecoveryOutcome.AMOUNT_MISMATCH, payment, leg, attempt, task, now));
    }

    private static RecoveryOutcome outcomeOf(InquiryFailure kind) {
        return switch (kind) {
            case NO_RESPONSE -> RecoveryOutcome.NO_RESPONSE;
            case UNTRUSTED -> RecoveryOutcome.INQUIRY_FAILED;
        };
    }

    /** Attempt의 next_check_at과 작업의 next_run_at이 같은 값이 되도록 한 번 계산한 시각을 둘 다에 쓴다. */
    private void reschedule(RecoveryOutcome outcome, Payment payment, PaymentLeg leg, PaymentAttempt attempt,
            RecoveryTask task, Instant now) {
        Instant next = now.plus(backoff.nextDelay(task.retriesBefore(outcome) + 1));
        applier.unresolved(payment, leg, attempt, next, now);
        task.reschedule(outcome, next, now);
    }
}
