package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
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
    private final PaymentEntryRepository entries;
    private final Clock clock;

    public PaymentCompletion(PaymentRepository payments, PaymentLegRepository legs,
            PaymentAttemptRepository attempts, PaymentEntryRepository entries, Clock clock) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.entries = entries;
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
            log.warn("이미 처리된 Attempt라 결과를 무시합니다: attemptId={}, attemptStatus={}, result={}",
                    attemptId, attempt.status(), describe(result));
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
                attempt.markSucceeded(approved.extTxId(), now);
                // 유일 제약(source_ref) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
                PaymentEntry entry = entries.saveAndFlush(PaymentEntry.authorized(attempt, now));
                leg.approve();
                payment.markPaid(leg, attempt, entry, now);
            }
            case GatewayResult.Declined declined -> {
                attempt.markRejected(now);
                leg.fail();
                payment.markFailed(now);
            }
            case GatewayResult.Unknown unknown -> {
                attempt.markUnknown(now, now.plus(FIRST_CHECK_DELAY));
                leg.markUnknown();
                payment.markUnknown(now);
            }
        }
    }

    /** 로그용 결과 요약. 승인은 extTxId, 거절은 declineCode만 담는다. */
    private static String describe(GatewayResult result) {
        return switch (result) {
            case GatewayResult.Approved approved -> "Approved(extTxId=" + approved.extTxId() + ")";
            case GatewayResult.Declined declined -> "Declined(declineCode=" + declined.declineCode() + ")";
            case GatewayResult.Unknown unknown -> "Unknown";
        };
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
