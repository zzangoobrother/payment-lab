package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

        List<LegLedger> ledgers() {
            return List.of(new LegLedger(leg, entry, null));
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
        ev.payment.markPaid(ev.ledgers(), NOW.plusSeconds(5));
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.PAID);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW.plusSeconds(5));
    }

    @Test
    void paidCannotBecomeFailed() {
        Evidence ev = new Evidence();
        ev.payment.markPaid(ev.ledgers(), NOW);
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
        foreignLeg.leg.approve();
        assertNotPaid(foreignLeg);

        // Leg가 APPROVED가 아님
        Evidence notApproved = new Evidence();
        notApproved.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        assertNotPaid(notApproved);

        // Entry의 Leg 불일치
        Evidence entryLeg = new Evidence();
        entryLeg.entry = PaymentEntry.authorized(succeededAttempt(11L, 100L, 80000, "tx-1"), NOW);
        assertNotPaid(entryLeg);

        // Entry가 승인 원장이 아님
        Evidence cancelEntry = new Evidence();
        cancelEntry.entry = PaymentEntry.canceled(canceledAttempt(10L, 100L, 80000, "cx-1"), null, NOW);
        assertNotPaid(cancelEntry);

        // 금액 불일치: Leg, Entry 각각
        Evidence legAmount = new Evidence();
        legAmount.leg = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(70000)), 10L);
        legAmount.leg.approve();
        assertNotPaid(legAmount);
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
    void legSumOverflowIsAmountMismatch() {
        assertThatThrownBy(() -> Payment.start("ORD-1", Channel.ONLINE, 7L, Money.won(80000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(Long.MAX_VALUE)),
                        new LegSpec(PaymentMethod.POINT, Money.won(Long.MAX_VALUE))), "GENERAL", NOW))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));
    }

    private static void assertNotPaid(Evidence ev) {
        assertThatThrownBy(() -> ev.payment.markPaid(ev.ledgers(), NOW))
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
        PaymentEntry authorization;
        PaymentEntry entry;

        List<CancelLedger> ledgers() {
            return List.of(new CancelLedger(leg, authorization, Money.won(80000), entry, LegStatus.CANCELING,
                    Money.ZERO, entry.amount()));
        }

        CancelEvidence_() {
            Evidence paid = new Evidence();
            payment = paid.payment;
            payment.markPaid(paid.ledgers(), NOW);
            authorization = paid.entry;
            payment.startCancel(NOW);
            attempt = canceledAttempt(10L, 200L, 80000, "cx-1");
            leg.assignActiveAttempt(100L);
            leg.approve();
            leg.startCancel(200L);
            leg.completeCancel(Money.won(80000));
            entry = PaymentEntry.canceled(attempt, CANCEL_ID, NOW);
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
        ev.payment.markPaid(ev.ledgers(), NOW);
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
        done.payment.completeCancel(CANCEL_ID, done.ledgers(), NOW);
        assertThatThrownBy(() -> done.payment.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(done.payment.status()).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    void completeCancelSucceedsWithFullEvidence() {
        CancelEvidence_ ev = new CancelEvidence_();
        ev.payment.completeCancel(CANCEL_ID, ev.ledgers(), NOW.plusSeconds(9));
        assertThat(ev.payment.status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(ev.payment.updatedAt()).isEqualTo(NOW.plusSeconds(9));
    }

    private static void assertNotCanceled(CancelEvidence_ ev) {
        assertThatThrownBy(() -> ev.payment.completeCancel(CANCEL_ID, ev.ledgers(), NOW.plusSeconds(9)))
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
            leg.completeCancel(Money.won(amount));
        }
        return leg;
    }

    @Test
    void completeCancelRequiresEvidence() {
        // Payment가 CANCELING이 아님
        Evidence notCanceling = new Evidence();
        assertThatThrownBy(() -> notCanceling.payment.completeCancel(CANCEL_ID, List.of(new CancelLedger(
                notCanceling.leg, notCanceling.entry, won(80000), null, LegStatus.CANCELING, won(0), won(0))), NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(notCanceling.payment.status()).isEqualTo(PaymentStatus.PROCESSING);

        // Leg가 CANCELED가 아님(CANCELING)
        CancelEvidence_ legNotCanceled = new CancelEvidence_();
        legNotCanceled.leg = legWith(80000, false, null);
        legNotCanceled.leg.startCancel(200L);
        assertNotCanceled(legNotCanceled);

        // Entry action이 CANCEL이 아님(승인 Entry)
        CancelEvidence_ authorizeEntry = new CancelEvidence_();
        authorizeEntry.entry = PaymentEntry.authorized(succeededAttempt(10L, 200L, 80000, "cx-1"), NOW);
        assertNotCanceled(authorizeEntry);

        // 금액 불일치: Leg, Entry 각각
        CancelEvidence_ legAmount = new CancelEvidence_();
        legAmount.leg = legWith(70000, true, 200L);
        assertNotCanceled(legAmount);
        CancelEvidence_ entryAmount = new CancelEvidence_();
        entryAmount.entry = PaymentEntry.canceled(canceledAttempt(10L, 200L, 70000, "cx-1"), CANCEL_ID, NOW);
        assertNotCanceled(entryAmount);

        // Leg가 다른 Payment 소속
        CancelEvidence_ foreignLeg = new CancelEvidence_();
        foreignLeg.leg = withId(PaymentLeg.start(999L, PaymentMethod.CARD, Money.won(80000)), 10L);
        foreignLeg.leg.assignActiveAttempt(100L);
        foreignLeg.leg.approve();
        foreignLeg.leg.startCancel(200L);
        foreignLeg.leg.completeCancel(Money.won(80000));
        assertNotCanceled(foreignLeg);

        // Entry가 다른 Leg 소속
        CancelEvidence_ entryOtherLeg = new CancelEvidence_();
        entryOtherLeg.entry = PaymentEntry.canceled(canceledAttempt(11L, 200L, 80000, "cx-1"), CANCEL_ID, NOW);
        assertNotCanceled(entryOtherLeg);
    }

    /** 카드 80,000 + 포인트 20,000 = 100,000 복합 결제 한 벌. 원장 금액은 인자로 바꿀 수 있다. */
    private static final class Composite {
        final Payment payment = withId(Payment.start("ORD-2", Channel.ONLINE, 7L, Money.won(100000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80000)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20000))), "GENERAL", NOW), 1L);
        final PaymentLeg card = withId(PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(80000)), 10L);
        final PaymentLeg point = withId(PaymentLeg.start(1L, PaymentMethod.POINT, Money.won(20000)), 11L);

        Composite() {
            card.approve();
        }

        LegLedger cardPaid(long amount) {
            return new LegLedger(card,
                    PaymentEntry.authorized(succeededAttempt(10L, 100L, amount, "tx-1"), NOW), null);
        }

        LegLedger pointPaid(long amount) {
            return new LegLedger(point, PaymentEntry.pointUsed(11L, Money.won(amount), NOW), null);
        }

        /** 둘 다 승인·결제 확정 뒤 취소를 마친 상태의 원장. */
        List<CancelLedger> cancelLedgers(long cardCancelAmount) {
            point.approvePoint();
            LegLedger cardLedger = cardPaid(80000);
            LegLedger pointLedger = pointPaid(20000);
            payment.markPaid(List.of(cardLedger, pointLedger), NOW);
            payment.startCancel(NOW);
            card.startCancel(200L);
            card.completeCancel(Money.won(80000));
            point.cancelPoint(Money.won(20000));
            return List.of(
                    new CancelLedger(card, cardLedger.authorization(), Money.won(80000), PaymentEntry.canceled(
                            canceledAttempt(10L, 200L, cardCancelAmount, "cx-1"), CANCEL_ID, NOW),
                            LegStatus.CANCELING, Money.ZERO, Money.won(cardCancelAmount)),
                    new CancelLedger(point, pointLedger.authorization(), Money.won(20000),
                            PaymentEntry.pointRestored(11L, CANCEL_ID, Money.won(20000), NOW),
                            LegStatus.APPROVED, Money.ZERO, Money.won(20000)));
        }
    }

    private static void assertCompositeNotPaid(Composite c, List<LegLedger> ledgers) {
        assertThatThrownBy(() -> c.payment.markPaid(ledgers, NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("승인 근거 불일치(I-02): ");
        assertThat(c.payment.status()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(c.payment.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void markPaidRequiresAllLegsApprovedAndSumEqualsAmount() {
        Composite pointPending = new Composite();
        assertCompositeNotPaid(pointPending, List.of(pointPending.cardPaid(80000), pointPending.pointPaid(20000)));

        Composite ok = new Composite();
        ok.point.approvePoint();
        ok.payment.markPaid(List.of(ok.cardPaid(80000), ok.pointPaid(20000)), NOW.plusSeconds(1));
        assertThat(ok.payment.status()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void markPaidRejectsCrossedAmountsWithMatchingTotal() {
        Composite c = new Composite();
        c.point.approvePoint();
        assertCompositeNotPaid(c, List.of(c.cardPaid(70000), c.pointPaid(30000)));
    }

    @Test
    void markPaidRejectsEntryOfAnotherLeg() {
        Composite c = new Composite();
        c.point.approvePoint();
        LegLedger otherLegEntry = new LegLedger(c.point,
                PaymentEntry.pointUsed(12L, Money.won(20000), NOW), null);
        assertCompositeNotPaid(c, List.of(c.cardPaid(80000), otherLegEntry));
    }

    @Test
    void markPaidRejectsDuplicateOrMissingLeg() {
        Composite c = new Composite();
        c.point.approvePoint();
        assertCompositeNotPaid(c, List.of(c.cardPaid(80000), c.cardPaid(80000)));
        assertCompositeNotPaid(c, List.of(c.cardPaid(80000)));
        assertCompositeNotPaid(c, List.of());
    }

    @Test
    void markPaidRejectsMissingAuthorizationOrPresentCancellation() {
        Composite c = new Composite();
        c.point.approvePoint();
        assertCompositeNotPaid(c, List.of(c.cardPaid(80000), new LegLedger(c.point, null, null)));
        assertCompositeNotPaid(c, List.of(c.cardPaid(80000), new LegLedger(c.point,
                c.pointPaid(20000).authorization(), PaymentEntry.pointRestored(11L, CANCEL_ID, Money.won(20000), NOW))));
    }

    private static CancelLedger with(CancelLedger ledger, PaymentEntry authorization, PaymentEntry cancellation) {
        return new CancelLedger(ledger.leg(), authorization, ledger.share(), cancellation, ledger.statusBefore(),
                ledger.canceledBefore(), ledger.canceledTotal());
    }

    private static void assertCompositeNotCanceled(Composite c, List<CancelLedger> ledgers) {
        assertThatThrownBy(() -> c.payment.completeCancel(CANCEL_ID, ledgers, NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("취소 근거 불일치(I-03): ");
        assertThat(c.payment.status()).isEqualTo(PaymentStatus.CANCELING);
    }

    @Test
    void completeCancelRequiresCancelEqualToShareAndLedgerSumPerLeg() {
        Composite ok = new Composite();
        ok.payment.completeCancel(CANCEL_ID, ok.cancelLedgers(80000), NOW.plusSeconds(1));
        assertThat(ok.payment.status()).isEqualTo(PaymentStatus.CANCELED);

        Composite c = new Composite();
        assertCompositeNotCanceled(c, c.cancelLedgers(70000));
    }

    @Test
    void completeCancelRejectsMissingCancellation() {
        Composite c = new Composite();
        List<CancelLedger> ledgers = c.cancelLedgers(80000);
        CancelLedger point = ledgers.get(1);
        assertCompositeNotCanceled(c, List.of(ledgers.get(0), with(point, point.authorization(), null)));
        assertCompositeNotCanceled(c, List.of(ledgers.get(0), with(point, null, point.cancellation())));
    }

    @Test
    void recoveringFailsOnlyWithCompensated() {
        Payment payment = startPayment(80000, 80000);
        payment.startRecovering(NOW.plusSeconds(1));
        assertThat(payment.status()).isEqualTo(PaymentStatus.RECOVERING);
        assertThat(payment.updatedAt()).isEqualTo(NOW.plusSeconds(1));
        assertThat(PaymentStatus.RECOVERING.isFinal()).isFalse();
        for (FailureEvidence evidence : FailureEvidence.values()) {
            if (evidence != FailureEvidence.COMPENSATED) {
                assertThatThrownBy(() -> payment.markFailed(evidence, NOW)).isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> payment.startCancel(NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> payment.markUnknown(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(payment.status()).isEqualTo(PaymentStatus.RECOVERING);

        payment.markFailed(FailureEvidence.COMPENSATED, NOW.plusSeconds(2));
        assertThat(payment.status()).isEqualTo(PaymentStatus.FAILED);

        Payment unknown = startPayment(80000, 80000);
        unknown.markUnknown(NOW);
        unknown.startRecovering(NOW);
        assertThat(unknown.status()).isEqualTo(PaymentStatus.RECOVERING);
        Payment paid = paidPayment();
        assertThatThrownBy(() -> paid.startRecovering(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void compensatedIsRejectedOutsideRecovering() {
        Payment processing = startPayment(80000, 80000);
        assertThatThrownBy(() -> processing.markFailed(FailureEvidence.COMPENSATED, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(processing.status()).isEqualTo(PaymentStatus.PROCESSING);
        processing.markUnknown(NOW);
        assertThatThrownBy(() -> processing.markFailed(FailureEvidence.COMPENSATED, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(processing.status()).isEqualTo(PaymentStatus.UNKNOWN);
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

    @Test
    void cardFailureEvidenceFailsFromProcessingAndUnknown() {
        for (FailureEvidence evidence : List.of(FailureEvidence.GATEWAY_DECLINED,
                FailureEvidence.CONFIRMED_NOT_PROCESSED, FailureEvidence.ALL_ROUTES_NOT_SENT)) {
            Payment processing = startPayment(80000, 80000);
            processing.markFailed(evidence, NOW.plusSeconds(1));
            assertThat(processing.status()).isEqualTo(PaymentStatus.FAILED);

            Payment unknown = startPayment(80000, 80000);
            unknown.markUnknown(NOW);
            unknown.markFailed(evidence, NOW.plusSeconds(1));
            assertThat(unknown.status()).isEqualTo(PaymentStatus.FAILED);
        }
    }

    @Test
    void pointConfirmationFailedCannotFailPayment() {
        Payment processing = startPayment(80000, 80000);
        Payment unknown = startPayment(80000, 80000);
        unknown.markUnknown(NOW);
        Payment recovering = startPayment(80000, 80000);
        recovering.startRecovering(NOW);
        for (Payment payment : List.of(processing, unknown, recovering)) {
            PaymentStatus before = payment.status();
            assertThatThrownBy(() -> payment.markFailed(FailureEvidence.POINT_CONFIRMATION_FAILED,
                    NOW.plusSeconds(7))).isInstanceOf(IllegalStateException.class);
            assertThat(payment.status()).isEqualTo(before);
            assertThat(payment.updatedAt()).isEqualTo(NOW);
        }
    }

    /** 실제 팩토리로 만든 원장의 필드 하나만 바꾼다. 운영 API에는 손상 원장을 만드는 경로를 두지 않는다. */
    private static void corrupt(PaymentEntry entry, String field, Object value) {
        ReflectionTestUtils.setField(entry, field, value);
    }

    @Test
    void markPaidRejectsPointEntryWithAttemptOrWrongSourceRef() {
        List<Map.Entry<String, Object>> corruptions = List.of(
                Map.entry("attemptId", 100L),
                Map.entry("sourceRef", "POINT:USE:12"),
                Map.entry("sourceRef", "POINT:RESTORE:11"));
        for (Map.Entry<String, Object> corruption : corruptions) {
            Composite c = new Composite();
            c.point.approvePoint();
            LegLedger point = c.pointPaid(20000);
            corrupt(point.authorization(), corruption.getKey(), corruption.getValue());
            assertCompositeNotPaid(c, List.of(c.cardPaid(80000), point));
        }
    }

    @Test
    void completeCancelRejectsPointEntriesWithAttemptOrWrongSourceRef() {
        List<Map.Entry<String, Object>> authorizationCorruptions = List.of(
                Map.entry("attemptId", 100L),
                Map.entry("sourceRef", "POINT:USE:12"),
                Map.entry("sourceRef", "POINT:RESTORE:11"));
        for (Map.Entry<String, Object> corruption : authorizationCorruptions) {
            Composite c = new Composite();
            List<CancelLedger> ledgers = c.cancelLedgers(80000);
            corrupt(ledgers.get(1).authorization(), corruption.getKey(), corruption.getValue());
            assertCompositeNotCanceled(c, ledgers);
            assertThat(c.payment.updatedAt()).isEqualTo(NOW);
        }

        List<Map.Entry<String, Object>> cancellationCorruptions = List.of(
                Map.entry("attemptId", 200L),
                Map.entry("sourceRef", "POINT:RESTORE:12:31"),
                Map.entry("sourceRef", "POINT:RESTORE:11:30"),
                Map.entry("sourceRef", "POINT:RESTORE:11"),
                Map.entry("sourceRef", "POINT:USE:11"));
        for (Map.Entry<String, Object> corruption : cancellationCorruptions) {
            Composite c = new Composite();
            List<CancelLedger> ledgers = c.cancelLedgers(80000);
            corrupt(ledgers.get(1).cancellation(), corruption.getKey(), corruption.getValue());
            assertCompositeNotCanceled(c, ledgers);
            assertThat(c.payment.updatedAt()).isEqualTo(NOW);
        }
    }

    // ---------- 취소 건 하나의 확정(I-03) ----------

    private static final long CANCEL_ID = 31L;

    private static Money won(long amount) {
        return Money.won(amount);
    }

    private static Money canceled(long amount) {
        return Money.won(amount);
    }

    private static Payment cancelingPayment(long amount) {
        Payment payment = withId(startPayment(amount, amount), 1L);
        ReflectionTestUtils.setField(payment, "status", PaymentStatus.CANCELING);
        return payment;
    }

    private static PaymentLeg legIn(PaymentMethod method, long id, long amount, LegStatus status, Money canceledAmount) {
        PaymentLeg leg = withId(PaymentLeg.start(1L, method, Money.won(amount)), id);
        ReflectionTestUtils.setField(leg, "status", status);
        ReflectionTestUtils.setField(leg, "canceledAmount", canceledAmount);
        return leg;
    }

    private static PaymentLeg cardLeg(long amount, LegStatus status, Money canceledAmount) {
        return legIn(PaymentMethod.CARD, 10L, amount, status, canceledAmount);
    }

    private static PaymentLeg pointLeg(long amount, LegStatus status, Money canceledAmount) {
        return legIn(PaymentMethod.POINT, 11L, amount, status, canceledAmount);
    }

    private static PaymentEntry authorized(PaymentLeg card) {
        return PaymentEntry.authorized(succeededAttempt(card.id(), 100L, card.amount().value(), "tx-1"), NOW);
    }

    private static PaymentEntry used(PaymentLeg point) {
        return PaymentEntry.pointUsed(point.id(), point.amount(), NOW);
    }

    private static PaymentEntry canceledEntry(PaymentLeg card, long share) {
        return PaymentEntry.canceled(canceledAttempt(card.id(), 200L, share, "cx-1"), CANCEL_ID, NOW);
    }

    private static PaymentEntry restoredEntry(PaymentLeg point, long share) {
        return PaymentEntry.pointRestored(point.id(), CANCEL_ID, Money.won(share), NOW);
    }

    /** 포인트가 먼저 다 취소된 결제에서 카드의 마지막 몫을 취소한다(C-12a의 도메인 부분). */
    @Test
    void completesWhenPointLegWasFullyCanceledEarlier() {
        Payment payment = cancelingPayment(2);
        PaymentLeg card = cardLeg(1, LegStatus.CANCELED, canceled(1));
        PaymentLeg point = pointLeg(1, LegStatus.CANCELED, canceled(1));

        payment.completeCancel(CANCEL_ID, List.of(
                new CancelLedger(card, authorized(card), won(1), canceledEntry(card, 1), LegStatus.CANCELING, won(0),
                        won(1)),
                new CancelLedger(point, used(point), won(0), null, LegStatus.CANCELED, won(1), won(1))), NOW);

        assertThat(payment.status()).isEqualTo(PaymentStatus.CANCELED);
    }

    /** 카드 80 중 30, 포인트 20 중 10을 처음 취소한 정상 근거. 각 테스트가 하나만 어긋나게 만든다. */
    private static final class Partial {
        final Payment payment = cancelingPayment(100);
        final PaymentLeg card = cardLeg(80, LegStatus.APPROVED, canceled(30));
        final PaymentLeg point = pointLeg(20, LegStatus.APPROVED, canceled(10));

        CancelLedger cardLedger(long share, PaymentEntry cancellation, LegStatus before, long canceledBefore,
                long total) {
            return new CancelLedger(card, authorized(card), won(share), cancellation, before, won(canceledBefore),
                    won(total));
        }

        CancelLedger pointLedger(long share, PaymentEntry cancellation, LegStatus before, long canceledBefore,
                long total) {
            return new CancelLedger(point, used(point), won(share), cancellation, before, won(canceledBefore),
                    won(total));
        }

        CancelLedger cardOk() {
            return cardLedger(30, canceledEntry(card, 30), LegStatus.CANCELING, 0, 30);
        }

        CancelLedger pointOk() {
            return pointLedger(10, restoredEntry(point, 10), LegStatus.APPROVED, 0, 10);
        }
    }

    private static void assertCancelRejected(Partial c, CancelLedger... ledgers) {
        assertThatThrownBy(() -> c.payment.completeCancel(CANCEL_ID, List.of(ledgers), NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("취소 근거 불일치(I-03): ");
        assertThat(c.payment.status()).isEqualTo(PaymentStatus.CANCELING);
        assertThat(c.payment.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void partialCancelOfEveryLegStaysPaid() {
        Partial c = new Partial();

        c.payment.completeCancel(CANCEL_ID, List.of(c.cardOk(), c.pointOk()), NOW.plusSeconds(1));

        assertThat(c.payment.status()).isEqualTo(PaymentStatus.PAID);
        assertThat(c.payment.updatedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void fullCancelOfOnlyOneLegStaysPaid() {
        Partial c = new Partial();
        ReflectionTestUtils.setField(c.point, "status", LegStatus.CANCELED);
        ReflectionTestUtils.setField(c.point, "canceledAmount", won(20));

        c.payment.completeCancel(CANCEL_ID, List.of(c.cardOk(),
                c.pointLedger(20, restoredEntry(c.point, 20), LegStatus.APPROVED, 0, 20)), NOW);

        assertThat(c.payment.status()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void completeCancelRejectsMismatchedEvidence() {
        Partial missingEntry = new Partial();
        assertCancelRejected(missingEntry, missingEntry.cardOk(),
                missingEntry.pointLedger(10, null, LegStatus.APPROVED, 0, 10));

        Partial zeroShareWithEntry = new Partial();
        assertCancelRejected(zeroShareWithEntry, zeroShareWithEntry.cardOk(), zeroShareWithEntry.pointLedger(0,
                restoredEntry(zeroShareWithEntry.point, 10), LegStatus.APPROVED, 10, 10));

        Partial zeroShareAmountMoved = new Partial();
        assertCancelRejected(zeroShareAmountMoved, zeroShareAmountMoved.cardOk(),
                zeroShareAmountMoved.pointLedger(0, null, LegStatus.APPROVED, 0, 10));

        Partial zeroShareStatusMoved = new Partial();
        assertCancelRejected(zeroShareStatusMoved, zeroShareStatusMoved.cardOk(),
                zeroShareStatusMoved.pointLedger(0, null, LegStatus.CANCELED, 10, 10));

        Partial entryAmount = new Partial();
        assertCancelRejected(entryAmount, entryAmount.cardLedger(30, canceledEntry(entryAmount.card, 29),
                LegStatus.CANCELING, 0, 30), entryAmount.pointOk());

        // 금액이 같아도 앞선 다른 취소 건의 원장이면 막는다
        Partial otherCancel = new Partial();
        assertCancelRejected(otherCancel, otherCancel.cardLedger(30, PaymentEntry.canceled(
                canceledAttempt(10L, 200L, 30, "cx-1"), CANCEL_ID - 1, NOW), LegStatus.CANCELING, 0, 30),
                otherCancel.pointOk());
        Partial otherPointCancel = new Partial();
        assertCancelRejected(otherPointCancel, otherPointCancel.cardOk(), otherPointCancel.pointLedger(10,
                PaymentEntry.pointRestored(11L, CANCEL_ID - 1, won(10), NOW), LegStatus.APPROVED, 0, 10));

        Partial sum = new Partial();
        assertCancelRejected(sum, sum.cardLedger(30, canceledEntry(sum.card, 30), LegStatus.CANCELING, 0, 31),
                sum.pointOk());

        Partial missingLeg = new Partial();
        assertCancelRejected(missingLeg, missingLeg.cardOk());
        Partial duplicatedLeg = new Partial();
        assertCancelRejected(duplicatedLeg, duplicatedLeg.cardOk(), duplicatedLeg.cardOk());
    }

    @Test
    void completeCancelRequiresLegStatusMatchingCanceledAmount() {
        Partial fullButApproved = new Partial();
        ReflectionTestUtils.setField(fullButApproved.point, "canceledAmount", won(20));
        assertCancelRejected(fullButApproved, fullButApproved.cardOk(), fullButApproved.pointLedger(20,
                restoredEntry(fullButApproved.point, 20), LegStatus.APPROVED, 0, 20));

        Partial partialButCanceled = new Partial();
        ReflectionTestUtils.setField(partialButCanceled.point, "status", LegStatus.CANCELED);
        assertCancelRejected(partialButCanceled, partialButCanceled.cardOk(), partialButCanceled.pointOk());
    }
}
