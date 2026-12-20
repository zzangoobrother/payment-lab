package com.paymentlab.payment.application;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paymentlab.payment.domain.FailureEvidence;
import com.paymentlab.payment.domain.NotSentReason;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** 실패 근거가 Payment와 Leg 양쪽에 올바르게 전달되는지 확인한다(최종 상태만으로는 enum 뒤바뀜을 못 잡는다). */
class AttemptResultApplierTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:07Z");

    private final AttemptResultApplier applier = new AttemptResultApplier(mock(PaymentEntryRepository.class));
    private final Payment payment = mock(Payment.class);
    private final PaymentLeg leg = mock(PaymentLeg.class);
    private final PaymentAttempt attempt = mock(PaymentAttempt.class);

    AttemptResultApplierTest() {
        when(payment.id()).thenReturn(1L);
        when(leg.id()).thenReturn(2L);
        when(leg.paymentId()).thenReturn(1L);
        when(leg.activeAttemptId()).thenReturn(3L);
        when(attempt.id()).thenReturn(3L);
        when(attempt.legId()).thenReturn(2L);
    }

    @Test
    void declinePassesGatewayDeclinedToPaymentAndLeg() {
        applier.decline(payment, leg, attempt, NOW);

        verify(attempt).markRejected(NOW);
        verify(leg).fail(eq(FailureEvidence.GATEWAY_DECLINED));
        verify(payment).markFailed(eq(FailureEvidence.GATEWAY_DECLINED), any());
    }

    @Test
    void allRoutesNotSentPassesEvidenceToPaymentAndLeg() {
        applier.allRoutesNotSent(payment, leg, attempt, NotSentReason.CIRCUIT_OPEN, NOW);

        verify(attempt).markNotSent(NotSentReason.CIRCUIT_OPEN, NOW);
        verify(leg).fail(eq(FailureEvidence.ALL_ROUTES_NOT_SENT));
        verify(payment).markFailed(eq(FailureEvidence.ALL_ROUTES_NOT_SENT), any());
    }

    @Test
    void notSentPassesConfirmedNotProcessedToPaymentAndLeg() {
        applier.notSent(payment, leg, attempt, NOW);

        verify(attempt).markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, NOW);
        verify(leg).fail(eq(FailureEvidence.CONFIRMED_NOT_PROCESSED));
        verify(payment).markFailed(eq(FailureEvidence.CONFIRMED_NOT_PROCESSED), any());
    }
}
