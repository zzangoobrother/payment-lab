package com.paymentlab.recovery.application;

import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import java.util.NoSuchElementException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 복구 반영 트랜잭션의 잠금. 승인·취소 반영기가 같은 순서(Payment -> Leg -> Attempt -> 작업)로 잠그도록 한 곳에 둔다.
 * 호출자의 트랜잭션에 참여해야 한다. TX2의 {@code AttemptLocker}와 달리 작업 행까지 잠그고,
 * 선점 version·owner와 작업 상태 검사는 {@link RecoveryGuard}가 맡는다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class RecoveryLocker {

    /** 잠근 엔티티 묶음. */
    record Locked(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task) {
    }

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final RecoveryTaskRepository tasks;

    RecoveryLocker(PaymentRepository payments, PaymentLegRepository legs, PaymentAttemptRepository attempts,
            RecoveryTaskRepository tasks) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.tasks = tasks;
    }

    Locked lock(ClaimedTask claimed) {
        long attemptId = claimed.attemptId();
        // 엔티티를 영속성 컨텍스트에 올리지 않도록 상위 ID만 스칼라로 조회한다
        long legId = attempts.findLegIdById(attemptId)
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + attemptId));
        long paymentId = legs.findPaymentIdById(legId)
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + legId));

        Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
        PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
        PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();
        RecoveryTask task = tasks.findForUpdateById(claimed.taskId()).orElseThrow();
        return new Locked(payment, leg, attempt, task);
    }
}
