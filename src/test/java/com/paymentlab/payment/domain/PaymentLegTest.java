package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import org.junit.jupiter.api.Test;

class PaymentLegTest {

    private static PaymentLeg leg() {
        return PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000));
    }

    @Test
    void approvedCannotBecomeFailed() {
        PaymentLeg leg = leg();
        leg.approve();
        assertThatThrownBy(() -> leg.fail(FailureEvidence.GATEWAY_DECLINED)).isInstanceOf(IllegalStateException.class);
        assertThat(leg.status()).isEqualTo(LegStatus.APPROVED);
    }

    @Test
    void failedCannotBecomeApproved() {
        PaymentLeg leg = leg();
        leg.fail(FailureEvidence.GATEWAY_DECLINED);
        assertThatThrownBy(leg::approve).isInstanceOf(IllegalStateException.class);
        assertThat(leg.status()).isEqualTo(LegStatus.FAILED);
    }

    @Test
    void cannotReplaceActiveAttempt() {
        PaymentLeg leg = leg();
        leg.assignActiveAttempt(100L);
        assertThatThrownBy(() -> leg.assignActiveAttempt(101L)).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void rejectsZeroAmount() {
        assertThatThrownBy(() -> PaymentLeg.start(1L, PaymentMethod.CARD, Money.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failRequiresEvidence() {
        PaymentLeg leg = leg();
        assertThatThrownBy(() -> leg.fail(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(leg.status()).isEqualTo(LegStatus.PROCESSING);
    }

    @Test
    void markUnknownIsIdempotentFromUnknown() {
        PaymentLeg leg = leg();
        leg.markUnknown();
        leg.markUnknown();
        assertThat(leg.status()).isEqualTo(LegStatus.UNKNOWN);
    }
}
