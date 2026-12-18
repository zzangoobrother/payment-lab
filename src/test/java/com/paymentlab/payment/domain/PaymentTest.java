package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static Payment startPayment(long amount, long legAmount) {
        return Payment.start("ORD-1", Channel.ONLINE, 7L, Money.won(amount),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(legAmount))), NOW);
    }

    private static <T> T withId(T entity, long id) {
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private static PaymentAttempt succeededAttempt(long legId, long id, long amount, String txId) {
        PaymentAttempt attempt = withId(
                PaymentAttempt.authorizeSending(legId, "MOCKPG", "mr-1", Money.won(amount), NOW), id);
        attempt.markSucceeded(txId, NOW);
        return attempt;
    }

    /** 승인 근거 한 벌: 모든 불변식을 만족하는 상태로 만든다. */
    private static final class Evidence {
        Payment payment = withId(startPayment(80000, 80000), 1L);
        PaymentLeg leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        PaymentAttempt attempt = succeededAttempt(10L, 100L, 80000, "tx-1");
        PaymentEntry entry;

        Evidence() {
            leg.assignActiveAttempt(100L);
            leg.approve();
            entry = PaymentEntry.authorized(attempt, NOW);
        }
    }

    @Test
    void startsProcessingWhenLegSumEqualsAmount() {
        Payment payment = startPayment(80000, 80000);
        assertThat(payment.status()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(payment.currency()).isEqualTo("KRW");
        assertThat(payment.amount()).isEqualTo(Money.won(80000));
    }

    @Test
    void rejectsLegSumMismatch() {
        assertThatThrownBy(() -> startPayment(80000, 70000))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));
    }

    @Test
    void rejectsNonPositiveLegAmount() {
        assertThatThrownBy(() -> startPayment(80000, 0))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));
    }

    @Test
    void unknownCanBecomePaid() {
        Evidence ev = new Evidence();
        ev.payment.markUnknown(NOW);
        ev.payment.markPaid(ev.leg, ev.attempt, ev.entry, NOW.plusSeconds(5));
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.PAID);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW.plusSeconds(5));
    }

    @Test
    void paidCannotBecomeFailed() {
        Evidence ev = new Evidence();
        ev.payment.markPaid(ev.leg, ev.attempt, ev.entry, NOW);
        assertThatThrownBy(() -> ev.payment.markFailed(FailureEvidence.GATEWAY_DECLINED, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void finalStatusesArePaidAndFailedOnly() {
        assertThat(PaymentStatus.PAID.isFinal()).isTrue();
        assertThat(PaymentStatus.FAILED.isFinal()).isTrue();
        assertThat(PaymentStatus.PROCESSING.isFinal()).isFalse();
        assertThat(PaymentStatus.UNKNOWN.isFinal()).isFalse();
    }

    @Test
    void rejectsInvalidApprovalEvidence() {
        // 소속 불일치: Leg가 다른 Payment 소속
        Evidence foreignLeg = new Evidence();
        foreignLeg.leg = withId(PaymentLeg.start(999L, PaymentMethod.CARD, Money.won(80000)), 10L);
        foreignLeg.leg.assignActiveAttempt(100L);
        foreignLeg.leg.approve();
        assertNotPaid(foreignLeg);

        // 활성 시도 불일치
        Evidence otherAttempt = new Evidence();
        otherAttempt.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        otherAttempt.leg.assignActiveAttempt(555L);
        otherAttempt.leg.approve();
        assertNotPaid(otherAttempt);

        // 활성 시도 없음
        Evidence noActive = new Evidence();
        noActive.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        noActive.leg.approve();
        assertNotPaid(noActive);

        // Leg가 APPROVED가 아님
        Evidence notApproved = new Evidence();
        notApproved.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        notApproved.leg.assignActiveAttempt(100L);
        assertNotPaid(notApproved);

        // Attempt가 SUCCEEDED가 아님 (Entry는 별도의 성공 시도에서 만든다)
        Evidence notSucceeded = new Evidence();
        notSucceeded.attempt = withId(
                PaymentAttempt.authorizeSending(10L, "MOCKPG", "mr-1", Money.won(80000), NOW), 100L);
        assertNotPaid(notSucceeded);

        // Entry의 Leg/Attempt 불일치
        Evidence entryLeg = new Evidence();
        entryLeg.entry = PaymentEntry.authorized(succeededAttempt(11L, 100L, 80000, "tx-1"), NOW);
        assertNotPaid(entryLeg);
        Evidence entryAttempt = new Evidence();
        entryAttempt.entry = PaymentEntry.authorized(succeededAttempt(10L, 101L, 80000, "tx-1"), NOW);
        assertNotPaid(entryAttempt);

        // 금액 불일치: Leg, Attempt, Entry 각각
        Evidence legAmount = new Evidence();
        legAmount.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(70000)), 10L);
        legAmount.leg.assignActiveAttempt(100L);
        legAmount.leg.approve();
        assertNotPaid(legAmount);
        Evidence attemptAmount = new Evidence();
        attemptAmount.attempt = succeededAttempt(10L, 100L, 70000, "tx-1");
        attemptAmount.entry = PaymentEntry.authorized(attemptAmount.attempt, NOW);
        assertNotPaid(attemptAmount);
        Evidence entryAmount = new Evidence();
        entryAmount.entry = PaymentEntry.authorized(succeededAttempt(10L, 100L, 70000, "tx-1"), NOW);
        assertNotPaid(entryAmount);

        // ID가 없으면(null) 일치로 취급하지 않는다
        Evidence noIds = new Evidence();
        ReflectionTestUtils.setField(noIds.payment, "id", null);
        ReflectionTestUtils.setField(noIds.leg, "paymentId", null);
        assertNotPaid(noIds);
    }

    @Test
    void rejectsMismatchedSourceRef() {
        Evidence ev = new Evidence();
        ev.entry = PaymentEntry.authorized(succeededAttempt(10L, 100L, 80000, "tx-other"), NOW);
        assertNotPaid(ev);
    }

    @Test
    void legSumOverflowIsAmountMismatch() {
        assertThatThrownBy(() -> Payment.start("ORD-1", Channel.ONLINE, 7L, Money.won(80000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(Long.MAX_VALUE)),
                        new LegSpec(PaymentMethod.POINT, Money.won(Long.MAX_VALUE))), NOW))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));
    }

    private static void assertNotPaid(Evidence ev) {
        assertThatThrownBy(() -> ev.payment.markPaid(ev.leg, ev.attempt, ev.entry, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void markFailedRequiresEvidence() {
        Evidence ev = new Evidence();
        assertThatThrownBy(() -> ev.payment.markFailed(null, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void markUnknownIsIdempotentFromUnknown() {
        Evidence ev = new Evidence();
        ev.payment.markUnknown(NOW);
        ev.payment.markUnknown(NOW.plusSeconds(5));
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.UNKNOWN);
        // 이미 UNKNOWN이면 상태와 갱신 시각 모두 그대로 둔다
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW);
    }
}
