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

    private static PaymentLeg approvedLeg() {
        PaymentLeg leg = leg();
        leg.assignActiveAttempt(100L);
        leg.approve();
        return leg;
    }

    @Test
    void startCancelSwitchesActiveAttempt() {
        PaymentLeg leg = approvedLeg();
        leg.startCancel(200L);
        assertThat(leg.status()).isEqualTo(LegStatus.CANCELING);
        assertThat(leg.activeAttemptId()).isEqualTo(200L);

        leg.markCanceled();
        assertThat(leg.status()).isEqualTo(LegStatus.CANCELED);
        assertThat(leg.activeAttemptId()).isEqualTo(200L);
    }

    @Test
    void startCancelOnlyFromApproved() {
        PaymentLeg processing = leg();
        assertThatThrownBy(() -> processing.startCancel(200L)).isInstanceOf(IllegalStateException.class);
        assertThat(processing.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(processing.activeAttemptId()).isNull();

        PaymentLeg canceling = approvedLeg();
        canceling.startCancel(200L);
        assertThatThrownBy(() -> canceling.startCancel(201L)).isInstanceOf(IllegalStateException.class);
        assertThat(canceling.activeAttemptId()).isEqualTo(200L);
        assertThatThrownBy(() -> approvedLeg().markCanceled()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void restoreApprovedKeepsCancelAttemptActive() {
        PaymentLeg leg = approvedLeg();
        leg.startCancel(200L);
        assertThatThrownBy(() -> leg.restoreApproved(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(leg.status()).isEqualTo(LegStatus.CANCELING);

        leg.restoreApproved(CancelEvidence.GATEWAY_CANCEL_REJECTED);
        assertThat(leg.status()).isEqualTo(LegStatus.APPROVED);
        assertThat(leg.activeAttemptId()).isEqualTo(200L);

        assertThatThrownBy(() -> leg.restoreApproved(CancelEvidence.GATEWAY_CANCEL_REJECTED))
                .isInstanceOf(IllegalStateException.class);
    }
}
