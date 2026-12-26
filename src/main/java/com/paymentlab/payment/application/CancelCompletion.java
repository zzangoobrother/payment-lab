package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 취소 TX2. 결제사 응답을 취소 Attempt·Leg·Payment·원장에 한 트랜잭션으로 반영한다.
 * 잠금·검증은 {@link AttemptLocker}가 맡는다.
 * 작업 상태별 처리: PENDING은 기존 규칙, PARKED는 확정이면 작업을 DONE으로(RecoveryScheduling 구현),
 * 미확정이면 Attempt·결제에만 반영하고 작업은 그대로 두며, DONE이면 AttemptLocker가 변경 전에 걸러 빈 결과를 돌려준다.
 */
@Service
public class CancelCompletion {

    private static final Logger log = LoggerFactory.getLogger(CancelCompletion.class);

    private static final String TASK_TYPE = RecoveryScheduling.INQUIRE_CANCELLATION;

    private final AttemptLocker locker;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final Clock clock;
    private final AttemptMetrics metrics;

    public CancelCompletion(AttemptLocker locker, AttemptResultApplier applier, RecoveryScheduling recovery,
            Clock clock, AttemptMetrics metrics) {
        this.locker = locker;
        this.applier = applier;
        this.recovery = recovery;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * 결과를 반영하고, 이 요청이 반영한 응답 종류를 돌려준다.
     * 이미 다른 경로가 처리해 무시했으면 빈 결과다(호출자가 현재 상태로 응답한다).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<CancelResultKind> applyResult(long cancelAttemptId, CancelResult result) {
        Optional<AttemptLocker.Locked> locked = locker.lockAndVerify(cancelAttemptId, TASK_TYPE, "CANCEL",
                PaymentStatus.CANCELING, LegStatus.CANCELING, "취소 ", result.getClass().getSimpleName());
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        Payment payment = locked.get().payment();
        PaymentLeg leg = locked.get().leg();
        PaymentAttempt attempt = locked.get().attempt();

        Instant now = clock.instant();
        return Optional.of(switch (result) {
            case CancelResult.Canceled canceled -> {
                if (!matches(canceled.amount(), attempt)) {
                    unresolved(payment, leg, attempt, now, true);
                    yield CancelResultKind.IN_PROGRESS;
                }
                applier.cancel(payment, leg, attempt, canceled.cancelExtTxId(), now);
                metrics.initial(payment, attempt, Operation.CANCEL, Result.APPROVED);
                recovery.completeInquiry(cancelAttemptId, TASK_TYPE, now);
                yield CancelResultKind.CANCELED;
            }
            case CancelResult.Rejected rejected -> {
                if (!matches(rejected.amount(), attempt)) {
                    unresolved(payment, leg, attempt, now, true);
                    yield CancelResultKind.IN_PROGRESS;
                }
                applier.cancelRejected(payment, leg, attempt, now);
                metrics.initial(payment, attempt, Operation.CANCEL, Result.DECLINED);
                recovery.completeInquiry(cancelAttemptId, TASK_TYPE, now);
                yield CancelResultKind.REJECTED;
            }
            case CancelResult.Unknown unknown -> {
                unresolved(payment, leg, attempt, now, false);
                yield CancelResultKind.IN_PROGRESS;
            }
        });
    }

    private static boolean matches(Money resultAmount, PaymentAttempt attempt) {
        return attempt.amount().equals(resultAmount);
    }

    private void unresolved(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now,
            boolean amountMismatch) {
        // PENDING 작업이면 Attempt의 next_check_at과 작업의 next_run_at이 같은 값이어야 한다(PARKED는 작업을 바꾸지 않는다)
        Instant nextCheckAt = now.plus(PaymentCompletion.FIRST_CHECK_DELAY);
        applier.cancelUnresolved(payment, leg, attempt, nextCheckAt, now);
        metrics.initial(payment, attempt, Operation.CANCEL, Result.UNKNOWN);
        if (amountMismatch) {
            // 콜백은 커밋될 때만 실행되므로 작업 갱신보다 먼저 등록해도, 이후 단계가 실패해 롤백되면 남지 않는다
            warnAfterCommit(payment.id(), attempt.id());
        }
        recovery.scheduleInquiryAfterUnknown(attempt.id(), TASK_TYPE, nextCheckAt, now);
    }

    /** 커밋이 확정된 뒤에만 남긴다. 금액·외부 거래 ID는 로그에 넣지 않는다. */
    private static void warnAfterCommit(long paymentId, long attemptId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("취소 금액 불일치로 미확정을 유지합니다: paymentId={}, attemptId={}", paymentId, attemptId);
            }
        });
    }
}
