package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 취소 TX2. 결제사 응답을 취소 Attempt·Leg·Payment·원장에 한 트랜잭션으로 반영한다.
 * 작업이 PENDING이 아닐 때의 처리(PARKED 등)는 이 단계에서 다루지 않고 2a 규칙을 그대로 따른다.
 */
@Service
public class CancelCompletion {

    private static final Logger log = LoggerFactory.getLogger(CancelCompletion.class);

    private static final String TASK_TYPE = RecoveryTask.INQUIRE_CANCELLATION;

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final Clock clock;

    public CancelCompletion(PaymentRepository payments, PaymentLegRepository legs,
            PaymentAttemptRepository attempts, AttemptResultApplier applier, RecoveryScheduling recovery,
            Clock clock) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.applier = applier;
        this.recovery = recovery;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void applyResult(long cancelAttemptId, CancelResult result) {
        // 엔티티를 영속성 컨텍스트에 올리지 않도록 상위 ID만 스칼라로 조회한다
        long legId = attempts.findLegIdById(cancelAttemptId)
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + cancelAttemptId));
        long paymentId = legs.findPaymentIdById(legId)
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + legId));

        // 락 순서: Payment -> Leg -> Attempt -> 작업
        Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
        PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
        PaymentAttempt attempt = attempts.findForUpdateById(cancelAttemptId).orElseThrow();

        if (attempt.legId() != leg.id() || !leg.paymentId().equals(payment.id())) {
            throw inconsistent("소속 관계 불일치", payment, leg, attempt);
        }
        if (!"CANCEL".equals(attempt.operation())) {
            throw inconsistent("취소 Attempt가 아님", payment, leg, attempt);
        }
        if (attempt.status() != AttemptStatus.SENDING) {
            // 외부 응답 값(cancelExtTxId, rejectCode)은 로그에 남기지 않는다
            log.warn("이미 처리된 취소 Attempt라 결과를 무시합니다: paymentId={}, attemptId={}, attemptStatus={}, resultType={}",
                    paymentId, cancelAttemptId, attempt.status(), result.getClass().getSimpleName());
            return;
        }
        if (payment.status() != PaymentStatus.CANCELING || leg.status() != LegStatus.CANCELING) {
            throw inconsistent("Payment 또는 Leg가 CANCELING이 아님", payment, leg, attempt);
        }
        if (!attempt.id().equals(leg.activeAttemptId())) {
            throw inconsistent("활성 Attempt가 아님", payment, leg, attempt);
        }

        Instant now = clock.instant();
        switch (result) {
            case CancelResult.Canceled canceled -> {
                if (!matches(canceled.amount(), attempt)) {
                    unresolved(payment, leg, attempt, now, true);
                    return;
                }
                applier.cancel(payment, leg, attempt, canceled.cancelExtTxId(), now);
                recovery.completeInquiry(cancelAttemptId, TASK_TYPE, now);
            }
            case CancelResult.Rejected rejected -> {
                if (!matches(rejected.amount(), attempt)) {
                    unresolved(payment, leg, attempt, now, true);
                    return;
                }
                applier.cancelRejected(payment, leg, attempt, now);
                recovery.completeInquiry(cancelAttemptId, TASK_TYPE, now);
            }
            case CancelResult.Unknown unknown -> unresolved(payment, leg, attempt, now, false);
        }
    }

    private static boolean matches(Money resultAmount, PaymentAttempt attempt) {
        return attempt.amount().equals(resultAmount);
    }

    private void unresolved(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now,
            boolean amountMismatch) {
        // Attempt의 next_check_at과 작업의 next_run_at은 같은 값이어야 한다
        Instant nextCheckAt = now.plus(PaymentCompletion.FIRST_CHECK_DELAY);
        applier.cancelUnresolved(payment, leg, attempt, nextCheckAt, now);
        recovery.scheduleInquiryAfterUnknown(attempt.id(), TASK_TYPE, nextCheckAt, now);
        if (amountMismatch) {
            warnAfterCommit(payment.id(), attempt.id());
        }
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

    private IllegalStateException inconsistent(String reason, Payment payment, PaymentLeg leg,
            PaymentAttempt attempt) {
        log.error("취소 결과 반영 불가({}): paymentId={}, paymentStatus={}, legId={}, legStatus={}, "
                        + "activeAttemptId={}, attemptId={}, attemptStatus={}",
                reason, payment.id(), payment.status(), leg.id(), leg.status(), leg.activeAttemptId(),
                attempt.id(), attempt.status());
        return new IllegalStateException("취소 결과 반영 불가: " + reason + " (attemptId=" + attempt.id() + ")");
    }
}
