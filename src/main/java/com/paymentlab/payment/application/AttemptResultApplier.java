package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.FailureEvidence;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Attempt 결과를 Leg·Payment·원장에 반영하는 공용 로직. TX2와 복구 작업자가 함께 쓴다.
 * 트랜잭션을 열지 않으며, 호출자가 Payment -> Leg -> Attempt를 잠근 트랜잭션 안에서 부른다.
 * 근거와 Attempt 상태의 짝은 여기서 고정한다: GATEWAY_DECLINED는 REJECTED, CONFIRMED_NOT_PROCESSED는 NOT_SENT.
 */
@Component
public class AttemptResultApplier {

    private final PaymentEntryRepository entries;

    public AttemptResultApplier(PaymentEntryRepository entries) {
        this.entries = entries;
    }

    public void approve(Payment payment, PaymentLeg leg, PaymentAttempt attempt, String extTxId, Instant now) {
        attempt.markSucceeded(extTxId, now);
        // 유일 제약(source_ref) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
        PaymentEntry entry = entries.saveAndFlush(PaymentEntry.authorized(attempt, now));
        leg.approve();
        payment.markPaid(leg, attempt, entry, now);
    }

    public void decline(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        attempt.markRejected(now);
        leg.fail(FailureEvidence.GATEWAY_DECLINED);
        payment.markFailed(FailureEvidence.GATEWAY_DECLINED, now);
    }

    /** 결제사에서 처리되지 않았음이 확정된 경우. LEGACY Attempt는 도메인이 상태 변경 전에 거부한다. */
    public void notSent(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        attempt.markNotSent(now);
        leg.fail(FailureEvidence.CONFIRMED_NOT_PROCESSED);
        payment.markFailed(FailureEvidence.CONFIRMED_NOT_PROCESSED, now);
    }

    /** 아직 확정하지 못했다. SENDING이면 UNKNOWN으로 옮기고, 이미 UNKNOWN이면 다음 조회 시각만 다시 잡는다. */
    public void unresolved(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant nextCheckAt,
            Instant now) {
        if (attempt.status() == AttemptStatus.SENDING) {
            attempt.markUnknown(now, nextCheckAt);
        } else {
            attempt.rescheduleCheck(now, nextCheckAt);
        }
        leg.markUnknown();
        payment.markUnknown(now);
    }
}
