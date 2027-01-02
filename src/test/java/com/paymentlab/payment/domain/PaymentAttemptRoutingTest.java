package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 라우팅 확장: 시도 번호·정책 버전·미전송 사유와 우회 전용 닫기. */
class PaymentAttemptRoutingTest {

    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");
    private static final String VERSION = "2026-12-20.1";

    private final AttemptResultApplier applier = new AttemptResultApplier(mock(PaymentEntryRepository.class),
            mock(com.paymentlab.payment.application.PointLegSettlement.class), mock(PaymentAttemptRepository.class),
            mock(RecoveryScheduling.class), new com.paymentlab.payment.application.CompensationPolicy(3),
            mock(com.paymentlab.payment.infrastructure.PaymentCancelRepository.class),
            mock(com.paymentlab.payment.application.CancelFinalizer.class),
            mock(com.paymentlab.payment.application.PaymentEvents.class));

    private static <T> T withId(T entity, long id) {
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private static PaymentAttempt sending(long id, int attemptNo, String provider) {
        return withId(PaymentAttempt.authorizeSending(10L, attemptNo, provider, "req-" + id, Money.won(1000),
                VERSION, NOW), id);
    }

    /** Payment(1)·Leg(10)·Attempt(100)가 서로 연결된 PROCESSING 상태. */
    private static final class Fixture {
        Payment payment = withId(Payment.start("ORD-1", Channel.ONLINE, 7L, Money.won(1000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1000))), "GENERAL", NOW), 1L);
        PaymentLeg leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(1000)), 10L);
        PaymentAttempt attempt = sending(100L, 1, "A");

        Fixture() {
            leg.assignActiveAttempt(100L);
        }
    }

    @Test
    void authorizeSendingKeepsAttemptNoAndPolicyVersion() {
        PaymentAttempt a = PaymentAttempt.authorizeSending(1L, 2, "B", "req", Money.won(1000), VERSION, NOW);
        assertThat(a.attemptNo()).isEqualTo(2);
        assertThat(a.routePolicyVersion()).isEqualTo(VERSION);
        assertThat(a.notSentReason()).isNull();
    }

    @Test
    void authorizeSendingRejectsBlankPolicyVersionAndZeroAttemptNo() {
        assertThatThrownBy(() -> PaymentAttempt.authorizeSending(1L, 1, "A", "req", Money.won(1000), " ", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentAttempt.authorizeSending(1L, 1, "A", "req", Money.won(1000), null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentAttempt.authorizeSending(1L, 1, "A", "req", Money.won(1000),
                "x".repeat(33), NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentAttempt.authorizeSending(1L, 0, "A", "req", Money.won(1000), VERSION, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void markNotSentRecordsReason() {
        PaymentAttempt a = sending(100L, 1, "A");
        a.markNotSent(NotSentReason.CONNECT_FAILED, NOW);
        assertThat(a.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(a.notSentReason()).isEqualTo(NotSentReason.CONNECT_FAILED);
    }

    @Test
    void markNotSentRequiresReason() {
        PaymentAttempt a = sending(100L, 1, "A");
        assertThatThrownBy(() -> a.markNotSent(null, NOW)).isInstanceOf(NullPointerException.class);
        assertThat(a.status()).isEqualTo(AttemptStatus.SENDING);
    }

    @Test
    void closeForFailoverKeepsLegAndPaymentProcessing() {
        Fixture f = new Fixture();
        applier.closeForFailover(f.attempt, NotSentReason.CIRCUIT_OPEN, NOW);
        assertThat(f.attempt.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(f.attempt.notSentReason()).isEqualTo(NotSentReason.CIRCUIT_OPEN);
        assertThat(f.leg.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(f.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void closeForFailoverRejectsConfirmedNotProcessed() {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> applier.closeForFailover(f.attempt, NotSentReason.CONFIRMED_NOT_PROCESSED, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(f.attempt.status()).isEqualTo(AttemptStatus.SENDING);
    }

    @Test
    void allRoutesNotSentFailsPaymentWithEvidence() {
        Fixture f = new Fixture();
        applier.allRoutesNotSent(f.payment, f.leg, f.attempt, NotSentReason.BULKHEAD_FULL, NOW);
        assertThat(f.attempt.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(f.attempt.notSentReason()).isEqualTo(NotSentReason.BULKHEAD_FULL);
        assertThat(f.leg.status()).isEqualTo(LegStatus.FAILED);
        assertThat(f.payment.status()).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    void notSentUsesConfirmedNotProcessed() {
        Fixture f = new Fixture();
        applier.notSent(f.payment, f.leg, f.attempt, NOW);
        assertThat(f.attempt.notSentReason()).isEqualTo(NotSentReason.CONFIRMED_NOT_PROCESSED);
    }

    private static PaymentAttempt unknownAuthorize() {
        PaymentAttempt a = sending(100L, 1, "A");
        a.markUnknown(NOW, NOW.plusSeconds(30));
        return a;
    }

    private static PaymentAttempt sendingCancel() {
        return withId(PaymentAttempt.cancelSending(10L, 1, "A", "cancel-req", Money.won(1000), NOW), 200L);
    }

    @Test
    void routingReasonsAreRejectedForUnknownAuthorize() {
        for (NotSentReason reason : List.of(NotSentReason.CONNECT_FAILED, NotSentReason.CIRCUIT_OPEN,
                NotSentReason.BULKHEAD_FULL)) {
            PaymentAttempt a = unknownAuthorize();
            assertThatThrownBy(() -> a.markNotSent(reason, NOW.plusSeconds(1)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(a.status()).isEqualTo(AttemptStatus.UNKNOWN);
            assertThat(a.notSentReason()).isNull();
            assertThat(a.nextCheckAt()).isEqualTo(NOW.plusSeconds(30));
        }
    }

    @Test
    void routingReasonsAreRejectedForSendingCancel() {
        for (NotSentReason reason : List.of(NotSentReason.CONNECT_FAILED, NotSentReason.CIRCUIT_OPEN,
                NotSentReason.BULKHEAD_FULL)) {
            PaymentAttempt a = sendingCancel();
            Instant lease = a.leaseUntil();
            assertThatThrownBy(() -> a.markNotSent(reason, NOW.plusSeconds(1)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(a.status()).isEqualTo(AttemptStatus.SENDING);
            assertThat(a.notSentReason()).isNull();
            assertThat(a.leaseUntil()).isEqualTo(lease);
        }
    }

    @Test
    void confirmedNotProcessedStillWorksForUnknownAuthorizeAndSendingCancel() {
        PaymentAttempt unknown = unknownAuthorize();
        unknown.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, NOW.plusSeconds(1));
        assertThat(unknown.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(unknown.notSentReason()).isEqualTo(NotSentReason.CONFIRMED_NOT_PROCESSED);

        PaymentAttempt cancel = sendingCancel();
        cancel.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, NOW.plusSeconds(1));
        assertThat(cancel.status()).isEqualTo(AttemptStatus.NOT_SENT);
    }

    @Test
    void allRoutesNotSentRejectsConfirmedNotProcessedWithoutChangingAnything() {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> applier.allRoutesNotSent(f.payment, f.leg, f.attempt,
                NotSentReason.CONFIRMED_NOT_PROCESSED, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThat(f.attempt.status()).isEqualTo(AttemptStatus.SENDING);
        assertThat(f.attempt.notSentReason()).isNull();
        assertThat(f.leg.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(f.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void allRoutesNotSentRejectsUnknownAttemptWithoutChangingAnything() {
        Fixture f = new Fixture();
        f.attempt.markUnknown(NOW, NOW.plusSeconds(30));
        f.leg.markUnknown();
        f.payment.markUnknown(NOW);
        assertThatThrownBy(() -> applier.allRoutesNotSent(f.payment, f.leg, f.attempt,
                NotSentReason.CONNECT_FAILED, NOW.plusSeconds(1))).isInstanceOf(IllegalStateException.class);
        assertThat(f.attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(f.attempt.notSentReason()).isNull();
        assertThat(f.leg.status()).isEqualTo(LegStatus.UNKNOWN);
        assertThat(f.payment.status()).isEqualTo(PaymentStatus.UNKNOWN);
    }

    @Test
    void paymentKeepsCardGroup() {
        assertThat(new Fixture().payment.cardGroup()).isEqualTo("GENERAL");
    }
}
