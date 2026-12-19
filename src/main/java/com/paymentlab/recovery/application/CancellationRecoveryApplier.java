package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.domain.GatewayContract;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 취소 조회 결과 반영(짧은 TX). 잠금 순서와 공통 검사는 승인 반영기와 같고({@link RecoveryLocker},
 * {@link RecoveryGuard}), Payment·Leg는 CANCELING이어야 한다. 확정 전이는 TX2(CancelCompletion)와 같은
 * {@link AttemptResultApplier} 메서드를 쓴다. 다만 이 경로는 AttemptLocker를 쓰지 않는다. AttemptLocker는
 * SENDING만 허용하고 작업의 version·lease_owner를 보지 않기 때문에, 복구는 UNKNOWN까지 받는 자기 검사를 쓴다.
 * 설계 5.5 "취소 조회 반영" 표를 따른다. 반영 실패 재예약과 격리(5.6)는 이 클래스의 범위가 아니다.
 */
@Component
public class CancellationRecoveryApplier {

    private static final Logger log = LoggerFactory.getLogger(CancellationRecoveryApplier.class);

    /** 취소 조회 결과를 반영할 수 있는 Payment·Leg 상태. */
    private static final Set<PaymentStatus> OPEN_PAYMENT = Set.of(PaymentStatus.CANCELING);
    private static final Set<LegStatus> OPEN_LEG = Set.of(LegStatus.CANCELING);

    private final RecoveryLocker locker;
    private final AttemptResultApplier applier;
    private final RecoveryBackoff backoff;
    private final Clock clock;

    public CancellationRecoveryApplier(RecoveryLocker locker, AttemptResultApplier applier,
            RecoveryBackoff backoff, Clock clock) {
        this.locker = locker;
        this.applier = applier;
        this.backoff = backoff;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void apply(ClaimedTask claimed, CancellationInquiryResult result) {
        RecoveryLocker.Locked locked = locker.lock(claimed);
        Payment payment = locked.payment();
        PaymentLeg leg = locked.leg();
        PaymentAttempt attempt = locked.attempt();
        RecoveryTask task = locked.task();

        String discardReason = RecoveryGuard.discardReason(claimed, payment, leg, attempt, task,
                OPEN_PAYMENT, OPEN_LEG);
        if (discardReason != null) {
            RecoveryGuard.logDiscard(log, claimed.taskId(), claimed.attemptId(), discardReason);
            return;
        }

        Instant now = clock.instant();
        switch (result) {
            case CancellationInquiryResult.Canceled canceled -> {
                if (!matches(canceled.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return;
                }
                applier.cancel(payment, leg, attempt, canceled.cancelExtTxId(), now);
                task.complete(now);
            }
            case CancellationInquiryResult.Rejected rejected -> {
                if (!matches(rejected.amount(), attempt)) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return;
                }
                applier.cancelRejected(payment, leg, attempt, now);
                task.complete(now);
            }
            case CancellationInquiryResult.NotFoundFinal ignored -> {
                if (attempt.gatewayContract() != GatewayContract.WINDOWED) {
                    // 유효 기한을 보장하지 못하는 계약에서는 확정 미처리로 보지 않는다
                    reschedule(RecoveryOutcome.LEGACY_NOT_FOUND_FINAL, payment, leg, attempt, task, now);
                    return;
                }
                applier.cancelNotProcessed(payment, leg, attempt, now);
                task.complete(now);
            }
            case CancellationInquiryResult.Conflict ignored -> {
                // 정책: 충돌 상태에 들어올 때마다 한 번 경고한다. 연속 충돌은 경고하지 않고, 다른 결과를 거쳐 다시
                // 충돌이 되면 다시 경고한다. 격리하지 않는다(결제사 상태이지 반영 실패가 아니다)
                boolean first = task.lastOutcome() != RecoveryOutcome.CANCEL_CONFLICT;
                reschedule(RecoveryOutcome.CANCEL_CONFLICT, payment, leg, attempt, task, now);
                if (first) {
                    warnAfterCommit("취소 조회 충돌로 미확정을 유지합니다", payment.id(), attempt.id());
                }
            }
            case CancellationInquiryResult.NotFound ignored ->
                    reschedule(RecoveryOutcome.NOT_FOUND, payment, leg, attempt, task, now);
            case CancellationInquiryResult.Pending ignored ->
                    reschedule(RecoveryOutcome.PENDING, payment, leg, attempt, task, now);
            case CancellationInquiryResult.Failed ignored ->
                    reschedule(RecoveryOutcome.INQUIRY_FAILED, payment, leg, attempt, task, now);
        }
    }

    private static boolean matches(Money resultAmount, PaymentAttempt attempt) {
        return attempt.amount().equals(resultAmount);
    }

    private void amountMismatch(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        // 정책은 승인 반영기와 같다. 직전 결과가 이미 AMOUNT_MISMATCH인 연속 불일치는 경고하지 않는다
        boolean first = task.lastOutcome() != RecoveryOutcome.AMOUNT_MISMATCH;
        reschedule(RecoveryOutcome.AMOUNT_MISMATCH, payment, leg, attempt, task, now);
        if (first) {
            warnAfterCommit("조회 금액 불일치로 미확정을 유지합니다", payment.id(), attempt.id());
        }
    }

    /** 커밋이 확정된 뒤에만 남긴다. 금액·외부 거래 ID는 로그에 넣지 않는다. */
    private static void warnAfterCommit(String message, long paymentId, long attemptId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("{}: paymentId={}, attemptId={}", message, paymentId, attemptId);
            }
        });
    }

    /** Attempt의 next_check_at과 작업의 next_run_at이 같은 값이 되도록 한 번 계산한 시각을 둘 다에 쓴다. */
    private void reschedule(RecoveryOutcome outcome, Payment payment, PaymentLeg leg, PaymentAttempt attempt,
            RecoveryTask task, Instant now) {
        Instant next = now.plus(backoff.nextDelay(task.retryCount() + 1));
        applier.cancelUnresolved(payment, leg, attempt, next, now);
        task.reschedule(outcome, next, now);
    }
}
