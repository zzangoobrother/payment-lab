package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.application.AttemptMetrics;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.AttemptResultApplier.CompensationRetry;
import com.paymentlab.payment.domain.GatewayContract;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.AuthorizationReference;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.money.Money;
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
 * 취소 조회 결과 반영(짧은 TX). 잠금 순서와 공통 검사는 승인 반영기와 같고({@link RecoveryLocker},
 * {@link RecoveryGuard}), Leg는 CANCELING, Payment는 CANCELING(고객 취소) 또는 RECOVERING(보상 취소)이어야 한다.
 * RECOVERING이면 확정 결과의 도착 상태가 다르다(설계 5.7). 확정 전이는 TX2(CancelCompletion)와 같은
 * {@link AttemptResultApplier} 메서드를 쓴다. 다만 이 경로는 AttemptLocker를 쓰지 않는다. AttemptLocker는
 * SENDING만 허용하고 작업의 version·lease_owner를 보지 않기 때문에, 복구는 UNKNOWN까지 받는 자기 검사를 쓴다.
 * 설계 5.5 "취소 조회 반영" 표를 따른다. 불변식 위반으로 결과를 버리면 사유를 돌려주고, 재예약·격리 기록(5.6)은 작업자가 반영 트랜잭션이 끝난 뒤 {@link RecoveryFailureRecorder}로 한다.
 */
@Component
public class CancellationRecoveryApplier {

    private static final Logger log = LoggerFactory.getLogger(CancellationRecoveryApplier.class);

    /** 취소 조회 결과를 반영할 수 있는 Payment·Leg 상태. */
    private static final Set<PaymentStatus> OPEN_PAYMENT = Set.of(PaymentStatus.CANCELING,
            PaymentStatus.RECOVERING);
    private static final Set<LegStatus> OPEN_LEG = Set.of(LegStatus.CANCELING);

    private final RecoveryLocker locker;
    private final PaymentAttemptRepository attempts;
    private final AttemptResultApplier applier;
    private final RecoveryBackoff backoff;
    private final Clock clock;
    private final AttemptMetrics metrics;

    public CancellationRecoveryApplier(RecoveryLocker locker, PaymentAttemptRepository attempts,
            AttemptResultApplier applier, RecoveryBackoff backoff, Clock clock, AttemptMetrics metrics) {
        this.locker = locker;
        this.attempts = attempts;
        this.applier = applier;
        this.backoff = backoff;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ApplyFailure> apply(ClaimedTask claimed, CancellationInquiryResult result) {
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

        // 선점 뒤 원장 참조나 승인 거래 ID가 바뀌었다면 다른 원거래의 조회 결과로 확정하지 않는다
        if (!originalExtTxIdUnchanged(claimed, leg)) {
            // 불변식 위반이므로 실패로 돌려주어 작업자가 기록기로 남기게 한다
            RecoveryGuard.logDiscard(log, claimed.taskId(), claimed.attemptId(),
                    RecoveryGuard.Discard.failure(ApplyFailure.REQUEST_MISMATCH));
            return Optional.of(ApplyFailure.REQUEST_MISMATCH);
        }

        Instant now = clock.instant();
        // 정찰이 응답을 받지 못하면 그 거래의 조회 간격을 바꾸지 않는다(설계 5.3)
        if (claimed.probe() && result instanceof CancellationInquiryResult.Failed failed
                && failed.kind() == InquiryFailure.NO_RESPONSE) {
            task.releaseProbe(now);
            return Optional.empty();
        }
        boolean compensating = payment.status() == PaymentStatus.RECOVERING;
        Operation operation = compensating ? Operation.COMPENSATION_CANCEL : Operation.CANCEL;
        switch (result) {
            case CancellationInquiryResult.Canceled canceled -> {
                if (!matches(canceled.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                if (compensating) {
                    applier.compensated(payment, leg, attempt, canceled.cancelExtTxId(), now);
                } else {
                    applier.cancel(payment, leg, attempt, canceled.cancelExtTxId(), now);
                }
                metrics.recovered(payment, attempt, operation, Result.APPROVED, now);
                task.complete(now);
            }
            case CancellationInquiryResult.Rejected rejected -> {
                if (!matches(rejected.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                if (compensating) {
                    applier.compensationRejected(payment, leg, attempt, now);
                    CompensationApplier.parkRejected(task, payment.id(), attempt.id(), now);
                } else {
                    applier.cancelRejected(payment, leg, attempt, now);
                    task.complete(now);
                }
                metrics.recovered(payment, attempt, operation, Result.DECLINED, now);
            }
            case CancellationInquiryResult.NotFoundFinal ignored -> {
                if (attempt.gatewayContract() != GatewayContract.WINDOWED) {
                    // 취소 Attempt는 항상 WINDOWED 계약으로 만들어지므로 현재는 도달하지 않는 방어 분기다.
                    // 계약 구성이 바뀌어도 유효 기한을 보장하지 못하는 계약에서는 확정 미처리로 보지 않는다
                    reschedule(RecoveryOutcome.LEGACY_NOT_FOUND_FINAL, payment, leg, attempt, task, now);
                    return Optional.empty();
                }
                if (compensating) {
                    retryCompensation(payment, leg, attempt, task, now);
                } else {
                    applier.cancelNotProcessed(payment, leg, attempt, now);
                    task.complete(now);
                }
                metrics.recovered(payment, attempt, operation, Result.NOT_SENT, now);
            }
            case CancellationInquiryResult.Conflict ignored ->
                // 결제사 상태이지 반영 실패가 아니므로 격리하지 않고 진입 시 한 번만 경고한다
                RecoveryGuard.rescheduleWarnOnEntry(log, task, RecoveryOutcome.CANCEL_CONFLICT,
                        "취소 조회 충돌로 미확정을 유지합니다", payment.id(), attempt.id(),
                        () -> reschedule(RecoveryOutcome.CANCEL_CONFLICT, payment, leg, attempt, task, now));
            case CancellationInquiryResult.NotFound ignored ->
                    reschedule(RecoveryOutcome.NOT_FOUND, payment, leg, attempt, task, now);
            case CancellationInquiryResult.Pending ignored ->
                    reschedule(RecoveryOutcome.PENDING, payment, leg, attempt, task, now);
            case CancellationInquiryResult.Failed failed ->
                    reschedule(outcomeOf(failed.kind()), payment, leg, attempt, task, now);
        }
        return Optional.empty();
    }

    private void retryCompensation(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        switch (applier.compensationNotProcessed(payment, leg, attempt, now)) {
            case CompensationRetry.Scheduled ignored -> task.complete(now);
            case CompensationRetry.Exhausted ignored -> {
                task.park(RecoveryOutcome.COMPENSATION_EXHAUSTED, now);
                RecoveryGuard.warnAfterCommit(log, "보상 취소 시도 상한에 도달해 작업을 격리합니다", payment.id(),
                        attempt.id());
            }
        }
    }

    /** 반영 시점에 다시 읽은 원거래 외부 거래 ID가 선점 때 값과 같은지. 승인 Attempt는 따로 잠그지 않는다. */
    private boolean originalExtTxIdUnchanged(ClaimedTask claimed, PaymentLeg leg) {
        return attempts.findAuthorizationReferenceByLegId(leg.id())
                .map(AuthorizationReference::extTxId)
                .map(current -> current.equals(claimed.originalExtTxId()))
                .orElse(false);
    }

    private static boolean matches(Money resultAmount, PaymentAttempt attempt) {
        return attempt.amount().equals(resultAmount);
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
        applier.cancelUnresolved(payment, leg, attempt, next, now);
        task.reschedule(outcome, next, now);
    }
}
