package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.GatewayResult;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** TX2. 결제사 응답을 Attempt·Leg·Payment·원장에 한 트랜잭션으로 반영한다. */
@Service
public class PaymentCompletion {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletion.class);

    /** 첫 상태 조회 간격(PDF p.9). */
    static final Duration FIRST_CHECK_DELAY = Duration.ofSeconds(5);

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final Clock clock;

    public PaymentCompletion(PaymentRepository payments, PaymentLegRepository legs,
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
    public void applyResult(long attemptId, GatewayResult result) {
        // 엔티티를 영속성 컨텍스트에 올리지 않도록 상위 ID만 스칼라로 조회한다
        long legId = attempts.findLegIdById(attemptId)
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + attemptId));
        long paymentId = legs.findPaymentIdById(legId)
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + legId));

        // 락 순서: Payment -> Leg -> Attempt (PDF p.8)
        Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
        PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
        PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();

        if (attempt.legId() != leg.id() || !leg.paymentId().equals(payment.id())) {
            throw inconsistent("소속 관계 불일치", payment, leg, attempt);
        }
        if (attempt.status() != AttemptStatus.SENDING) {
            // 외부 응답 값(extTxId, declineCode)은 로그에 남기지 않는다
            log.warn("이미 처리된 Attempt라 결과를 무시합니다: paymentId={}, attemptId={}, attemptStatus={}, resultType={}",
                    paymentId, attemptId, attempt.status(), result.getClass().getSimpleName());
            return;
        }
        if (payment.status() != PaymentStatus.PROCESSING || leg.status() != LegStatus.PROCESSING) {
            throw inconsistent("Payment 또는 Leg가 PROCESSING이 아님", payment, leg, attempt);
        }
        if (!attempt.id().equals(leg.activeAttemptId())) {
            throw inconsistent("활성 Attempt가 아님", payment, leg, attempt);
        }

        Instant now = clock.instant();
        switch (result) {
            case GatewayResult.Approved approved -> {
                applier.approve(payment, leg, attempt, approved.extTxId(), now);
                recovery.completeInquiry(attemptId, RecoveryTask.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Declined declined -> {
                applier.decline(payment, leg, attempt, now);
                recovery.completeInquiry(attemptId, RecoveryTask.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Unknown unknown -> {
                // Attempt의 next_check_at과 작업의 next_run_at은 같은 값이어야 한다
                Instant nextCheckAt = now.plus(FIRST_CHECK_DELAY);
                applier.unresolved(payment, leg, attempt, nextCheckAt, now);
                recovery.scheduleInquiryAfterUnknown(attemptId, RecoveryTask.INQUIRE_AUTHORIZATION, nextCheckAt, now);
            }
        }
    }

    private IllegalStateException inconsistent(String reason, Payment payment, PaymentLeg leg,
            PaymentAttempt attempt) {
        log.error("결과 반영 불가({}): paymentId={}, paymentStatus={}, legId={}, legStatus={}, "
                        + "activeAttemptId={}, attemptId={}, attemptStatus={}",
                reason, payment.id(), payment.status(), leg.id(), leg.status(), leg.activeAttemptId(),
                attempt.id(), attempt.status());
        return new IllegalStateException("결과 반영 불가: " + reason + " (attemptId=" + attempt.id() + ")");
    }
}
