package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** TX2. 결제사 응답을 Attempt·Leg·Payment·원장에 한 트랜잭션으로 반영한다. 잠금·검증은 {@link AttemptLocker}가 맡는다. */
@Service
public class PaymentCompletion {

    /** 첫 상태 조회 간격(PDF p.9). */
    static final Duration FIRST_CHECK_DELAY = Duration.ofSeconds(5);

    private final AttemptLocker locker;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final Clock clock;

    public PaymentCompletion(AttemptLocker locker, AttemptResultApplier applier, RecoveryScheduling recovery,
            Clock clock) {
        this.locker = locker;
        this.applier = applier;
        this.recovery = recovery;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void applyResult(long attemptId, GatewayResult result) {
        Optional<AttemptLocker.Locked> locked = locker.lockAndVerify(attemptId,
                RecoveryScheduling.INQUIRE_AUTHORIZATION, "AUTHORIZE",
                PaymentStatus.PROCESSING, LegStatus.PROCESSING, "", result.getClass().getSimpleName());
        if (locked.isEmpty()) {
            return;
        }
        Payment payment = locked.get().payment();
        PaymentLeg leg = locked.get().leg();
        PaymentAttempt attempt = locked.get().attempt();

        Instant now = clock.instant();
        switch (result) {
            case GatewayResult.Approved approved -> {
                applier.approve(payment, leg, attempt, approved.extTxId(), now);
                recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Declined declined -> {
                applier.decline(payment, leg, attempt, now);
                recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Unknown unknown -> {
                // Attempt의 next_check_at과 작업의 next_run_at은 같은 값이어야 한다
                Instant nextCheckAt = now.plus(FIRST_CHECK_DELAY);
                applier.unresolved(payment, leg, attempt, nextCheckAt, now);
                recovery.scheduleInquiryAfterUnknown(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION,
                        nextCheckAt, now);
            }
        }
    }
}
