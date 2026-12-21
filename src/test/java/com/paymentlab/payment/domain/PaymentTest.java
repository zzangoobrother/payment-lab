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
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(legAmount))), "GENERAL", NOW);
    }

    private static <T> T withId(T entity, long id) {
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private static PaymentAttempt succeededAttempt(long legId, long id, long amount, String txId) {
        PaymentAttempt attempt = withId(
                PaymentAttempt.authorizeSending(legId, 1, "MOCKPG", "mr-1", Money.won(amount), "2026-12-20.1", NOW), id);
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
                PaymentAttempt.authorizeSending(10L, 1, "MOCKPG", "mr-1", Money.won(80000), "2026-12-20.1", NOW), 100L);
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
    void markPaidRejectsNonAuthorizeAttempt() {
        // 다른 근거는 모두 정상이고 Attempt의 operation만 CANCEL로 바꾼다
        Evidence ev = new Evidence();
        ReflectionTestUtils.setField(ev.attempt, "operation", "CANCEL");
        assertThatThrownBy(() -> ev.payment.markPaid(ev.leg, ev.attempt, ev.entry, NOW.plusSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("승인 근거 불일치(I-02): AUTHORIZE Attempt가 아닙니다");
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW);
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
                        new LegSpec(PaymentMethod.POINT, Money.won(Long.MAX_VALUE))), "GENERAL", NOW))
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

    /** 취소 근거 한 벌: PAID였던 Payment가 CANCELING이고, Leg는 CANCELED, 취소 Attempt·Entry는 성공 상태다. */
    private static final class CancelEvidence_ {
        Payment payment;
        PaymentLeg leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        PaymentAttempt attempt;
        PaymentEntry entry;

        CancelEvidence_() {
            Evidence paid = new Evidence();
            payment = paid.payment;
            payment.markPaid(paid.leg, paid.attempt, paid.entry, NOW);
            payment.startCancel(NOW);
            attempt = canceledAttempt(10L, 200L, 80000, "cx-1");
            leg.assignActiveAttempt(100L);
            leg.approve();
            leg.startCancel(200L);
            leg.markCanceled();
            entry = PaymentEntry.canceled(attempt, NOW);
        }
    }

    private static PaymentAttempt canceledAttempt(long legId, long id, long amount, String txId) {
        PaymentAttempt attempt = withId(
                PaymentAttempt.cancelSending(legId, 2, "MOCKPG", "mr-c", Money.won(amount), NOW), id);
        attempt.markSucceeded(txId, NOW);
        return attempt;
    }

    private static Payment paidPayment() {
        Evidence ev = new Evidence();
        ev.payment.markPaid(ev.leg, ev.attempt, ev.entry, NOW);
        return ev.payment;
    }

    @Test
    void paidCanStartCancel() {
        Payment payment = paidPayment();
        payment.startCancel(NOW.plusSeconds(3));
        assertThat(payment.status()).isEqualTo(PaymentStatus.CANCELING);
        assertThat(payment.updatedAt()).isEqualTo(NOW.plusSeconds(3));
    }

    @Test
    void onlyPaidCanStartCancel() {
        Payment processing = startPayment(80000, 80000);
        assertThatThrownBy(() -> processing.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(processing.status()).isEqualTo(PaymentStatus.PROCESSING);

        Payment unknown = startPayment(80000, 80000);
        unknown.markUnknown(NOW);
        assertThatThrownBy(() -> unknown.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(unknown.status()).isEqualTo(PaymentStatus.UNKNOWN);

        Payment failed = startPayment(80000, 80000);
        failed.markFailed(FailureEvidence.GATEWAY_DECLINED, NOW);
        assertThatThrownBy(() -> failed.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(failed.status()).isEqualTo(PaymentStatus.FAILED);

        Payment canceling = paidPayment();
        canceling.startCancel(NOW);
        assertThatThrownBy(() -> canceling.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(canceling.status()).isEqualTo(PaymentStatus.CANCELING);

        CancelEvidence_ done = new CancelEvidence_();
        done.payment.markCanceled(done.leg, done.attempt, done.entry, NOW);
        assertThatThrownBy(() -> done.payment.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(done.payment.status()).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    void markCanceledSucceedsWithFullEvidence() {
        CancelEvidence_ ev = new CancelEvidence_();
        ev.payment.markCanceled(ev.leg, ev.attempt, ev.entry, NOW.plusSeconds(9));
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW.plusSeconds(9));
    }

    private static void assertNotCanceled(CancelEvidence_ ev) {
        assertThatThrownBy(() -> ev.payment.markCanceled(ev.leg, ev.attempt, ev.entry, NOW.plusSeconds(9)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.CANCELING);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW);
    }

    private static PaymentLeg legWith(long amount, boolean canceled, Long activeAttemptId) {
        PaymentLeg leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(amount)), 10L);
        leg.assignActiveAttempt(100L);
        leg.approve();
        if (canceled) {
            leg.startCancel(activeAttemptId);
            leg.markCanceled();
        }
        return leg;
    }

    @Test
    void markCanceledRequiresEvidence() {
        // Payment가 CANCELING이 아님
        Evidence notCanceling = new Evidence();
        assertThatThrownBy(() -> notCanceling.payment.markCanceled(notCanceling.leg, notCanceling.attempt,
                notCanceling.entry, NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(notCanceling.payment.status()).isEqualTo(PaymentStatus.PROCESSING);

        // Leg가 CANCELED가 아님(CANCELING)
        CancelEvidence_ legNotCanceled = new CancelEvidence_();
        legNotCanceled.leg = legWith(80000, false, null);
        legNotCanceled.leg.startCancel(200L);
        assertNotCanceled(legNotCanceled);

        // Leg의 활성 Attempt가 취소 Attempt가 아님
        CancelEvidence_ otherActive = new CancelEvidence_();
        otherActive.leg = legWith(80000, true, 555L);
        assertNotCanceled(otherActive);

        // Attempt가 SUCCEEDED가 아님
        CancelEvidence_ notSucceeded = new CancelEvidence_();
        notSucceeded.attempt = withId(
                PaymentAttempt.cancelSending(10L, 2, "MOCKPG", "mr-c", Money.won(80000), NOW), 200L);
        assertNotCanceled(notSucceeded);

        // Attempt operation이 CANCEL이 아님(승인 Attempt)
        CancelEvidence_ authorizeAttempt = new CancelEvidence_();
        authorizeAttempt.attempt = succeededAttempt(10L, 200L, 80000, "cx-1");
        assertNotCanceled(authorizeAttempt);

        // Entry action이 CANCEL이 아님(승인 Entry)
        CancelEvidence_ authorizeEntry = new CancelEvidence_();
        authorizeEntry.entry = PaymentEntry.authorized(succeededAttempt(10L, 200L, 80000, "cx-1"), NOW);
        assertNotCanceled(authorizeEntry);

        // Entry sourceRef가 Attempt와 다름
        CancelEvidence_ otherRef = new CancelEvidence_();
        otherRef.entry = PaymentEntry.canceled(canceledAttempt(10L, 200L, 80000, "cx-other"), NOW);
        assertNotCanceled(otherRef);

        // 금액 불일치: Leg, Attempt, Entry 각각
        CancelEvidence_ legAmount = new CancelEvidence_();
        legAmount.leg = legWith(70000, true, 200L);
        assertNotCanceled(legAmount);
        CancelEvidence_ attemptAmount = new CancelEvidence_();
        attemptAmount.attempt = canceledAttempt(10L, 200L, 70000, "cx-1");
        attemptAmount.entry = PaymentEntry.canceled(attemptAmount.attempt, NOW);
        assertNotCanceled(attemptAmount);
        CancelEvidence_ entryAmount = new CancelEvidence_();
        entryAmount.entry = PaymentEntry.canceled(canceledAttempt(10L, 200L, 70000, "cx-1"), NOW);
        assertNotCanceled(entryAmount);

        // 아래는 조건 하나만 어긋난 경우다. 다른 조건은 모두 맞추고 검사 줄마다 따로 걸리게 한다
        // Leg가 다른 Payment 소속
        CancelEvidence_ foreignLeg = new CancelEvidence_();
        foreignLeg.leg = withId(PaymentLeg.start(999L, PaymentMethod.CARD, Money.won(80000)), 10L);
        foreignLeg.leg.assignActiveAttempt(100L);
        foreignLeg.leg.approve();
        foreignLeg.leg.startCancel(200L);
        foreignLeg.leg.markCanceled();
        assertNotCanceled(foreignLeg);

        // 취소 Attempt가 다른 Leg 소속(Entry는 같은 sourceRef로 맞춘 올바른 Leg의 것)
        CancelEvidence_ attemptOtherLeg = new CancelEvidence_();
        attemptOtherLeg.attempt = canceledAttempt(11L, 200L, 80000, "cx-1");
        assertNotCanceled(attemptOtherLeg);

        // Entry가 다른 Leg 소속
        CancelEvidence_ entryOtherLeg = new CancelEvidence_();
        entryOtherLeg.entry = PaymentEntry.canceled(canceledAttempt(11L, 200L, 80000, "cx-1"), NOW);
        assertNotCanceled(entryOtherLeg);

        // Entry가 다른 Attempt 소속
        CancelEvidence_ entryOtherAttempt = new CancelEvidence_();
        entryOtherAttempt.entry = PaymentEntry.canceled(canceledAttempt(10L, 201L, 80000, "cx-1"), NOW);
        assertNotCanceled(entryOtherAttempt);

        // Attempt 금액만 다름(Entry는 80000)
        CancelEvidence_ onlyAttemptAmount = new CancelEvidence_();
        onlyAttemptAmount.attempt = canceledAttempt(10L, 200L, 70000, "cx-1");
        assertNotCanceled(onlyAttemptAmount);
    }

    @Test
    void restorePaidRequiresEvidence() {
        Payment canceling = paidPayment();
        canceling.startCancel(NOW);
        assertThatThrownBy(() -> canceling.restorePaid(null, NOW.plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(canceling.status()).isEqualTo(PaymentStatus.CANCELING);

        canceling.restorePaid(com.paymentlab.payment.domain.CancelEvidence.GATEWAY_CANCEL_REJECTED,
                NOW.plusSeconds(2));
        assertThat(canceling.status()).isEqualTo(PaymentStatus.PAID);
        assertThat(canceling.updatedAt()).isEqualTo(NOW.plusSeconds(2));

        Payment paid = paidPayment();
        assertThatThrownBy(() -> paid.restorePaid(
                com.paymentlab.payment.domain.CancelEvidence.CONFIRMED_CANCEL_NOT_PROCESSED, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(paid.status()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void canceledIsFinal() {
        assertThat(PaymentStatus.CANCELED.isFinal()).isTrue();
        assertThat(PaymentStatus.CANCELING.isFinal()).isFalse();
    }
}
