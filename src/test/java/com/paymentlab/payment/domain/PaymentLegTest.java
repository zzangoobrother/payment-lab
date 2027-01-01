package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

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

    private static PaymentLeg pointLeg() {
        return PaymentLeg.start(1L, PaymentMethod.POINT, Money.won(20000));
    }

    @Test
    void pointLegSkipsCancelingAndUnknown() {
        PaymentLeg point = pointLeg();
        assertThatThrownBy(point::markUnknown).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> point.cancelPoint(Money.won(20000))).isInstanceOf(IllegalStateException.class);
        point.approvePoint();
        assertThat(point.status()).isEqualTo(LegStatus.APPROVED);
        assertThatThrownBy(() -> point.startCancel(200L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(point::approvePoint).isInstanceOf(IllegalStateException.class);
        point.cancelPoint(Money.won(20000));
        assertThat(point.status()).isEqualTo(LegStatus.CANCELED);

        PaymentLeg card = leg();
        assertThatThrownBy(card::approvePoint).isInstanceOf(IllegalStateException.class);
        card.approve();
        assertThatThrownBy(() -> card.cancelPoint(Money.won(20000))).isInstanceOf(IllegalStateException.class);
        assertThat(card.status()).isEqualTo(LegStatus.APPROVED);
    }

    @Test
    void pointConfirmationFailureIsPointOnlyAndCompensatedIsNotLegEvidence() {
        PaymentLeg point = pointLeg();
        point.fail(FailureEvidence.POINT_CONFIRMATION_FAILED);
        assertThat(point.status()).isEqualTo(LegStatus.FAILED);
        PaymentLeg declinedPoint = pointLeg();
        declinedPoint.fail(FailureEvidence.GATEWAY_DECLINED);
        assertThat(declinedPoint.status()).isEqualTo(LegStatus.FAILED);

        PaymentLeg card = leg();
        assertThatThrownBy(() -> card.fail(FailureEvidence.POINT_CONFIRMATION_FAILED))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> card.fail(FailureEvidence.COMPENSATED)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> pointLeg().fail(FailureEvidence.COMPENSATED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(card.status()).isEqualTo(LegStatus.PROCESSING);
    }

    private static PaymentAttempt cancelAttempt(long legId, long id) {
        PaymentAttempt attempt = PaymentAttempt.cancelSending(legId, 1, "MOCKPG", "mr-" + id, Money.won(80000),
                Instant.parse("2026-12-14T00:00:00Z"));
        ReflectionTestUtils.setField(attempt, "id", id);
        return attempt;
    }

    private static PaymentAttempt notProcessed(long legId, long id) {
        PaymentAttempt attempt = cancelAttempt(legId, id);
        attempt.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, Instant.parse("2026-12-14T00:01:00Z"));
        return attempt;
    }

    private static PaymentLeg cancelingLeg(long activeAttemptId) {
        PaymentLeg leg = approvedLeg();
        ReflectionTestUtils.setField(leg, "id", 10L);
        leg.startCancel(activeAttemptId);
        return leg;
    }

    private static void rejectsSwitch(PaymentLeg leg, PaymentAttempt previous, PaymentAttempt next) {
        Long active = leg.activeAttemptId();
        assertThatThrownBy(() -> leg.switchActiveAttemptForCompensation(previous, next))
                .isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(active);
    }

    @Test
    void switchActiveAttemptForCompensationRequiresClosedPrevious() {
        PaymentLeg leg = cancelingLeg(200L);
        leg.switchActiveAttemptForCompensation(notProcessed(10L, 200L), cancelAttempt(10L, 201L));
        assertThat(leg.activeAttemptId()).isEqualTo(201L);
        assertThat(leg.status()).isEqualTo(LegStatus.CANCELING);

        // 앞 시도가 닫히지 않음
        rejectsSwitch(cancelingLeg(200L), cancelAttempt(10L, 200L), cancelAttempt(10L, 201L));
        // 앞 시도가 활성 시도가 아님
        rejectsSwitch(cancelingLeg(200L), notProcessed(10L, 199L), cancelAttempt(10L, 201L));
        // 다른 Leg 소속
        rejectsSwitch(cancelingLeg(200L), notProcessed(11L, 200L), cancelAttempt(10L, 201L));
        rejectsSwitch(cancelingLeg(200L), notProcessed(10L, 200L), cancelAttempt(11L, 201L));
        // 다음 시도가 SENDING이 아님
        rejectsSwitch(cancelingLeg(200L), notProcessed(10L, 200L), notProcessed(10L, 201L));
        // 승인 시도
        PaymentAttempt authorize = PaymentAttempt.authorizeSending(10L, 2, "MOCKPG", "mr-a", Money.won(80000),
                "2026-12-20.1", Instant.parse("2026-12-14T00:00:00Z"));
        ReflectionTestUtils.setField(authorize, "id", 201L);
        rejectsSwitch(cancelingLeg(200L), notProcessed(10L, 200L), authorize);
        PaymentAttempt previousAuthorize = PaymentAttempt.authorizeSending(10L, 2, "MOCKPG", "mr-b",
                Money.won(80000), "2026-12-20.1", Instant.parse("2026-12-14T00:00:00Z"));
        ReflectionTestUtils.setField(previousAuthorize, "id", 200L);
        previousAuthorize.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, Instant.parse("2026-12-14T00:01:00Z"));
        rejectsSwitch(cancelingLeg(200L), previousAuthorize, cancelAttempt(10L, 201L));
        // Leg가 CANCELING이 아님
        PaymentLeg approved = approvedLeg();
        ReflectionTestUtils.setField(approved, "id", 10L);
        rejectsSwitch(approved, notProcessed(10L, 100L), cancelAttempt(10L, 201L));
    }

    @Test
    void confirmedCancelFillsCanceledAmount() {
        PaymentLeg card = approvedLeg();
        card.startCancel(200L);
        assertThat(card.canceledAmount()).isEqualTo(Money.ZERO);
        card.markCanceled();
        assertThat(card.canceledAmount()).isEqualTo(Money.won(80000));

        PaymentLeg point = pointLeg();
        point.approvePoint();
        point.cancelPoint(Money.won(20000));
        assertThat(point.canceledAmount()).isEqualTo(Money.won(20000));
    }

    @Test
    void restoredCancelLeavesCanceledAmountZero() {
        PaymentLeg card = approvedLeg();
        card.startCancel(200L);
        card.restoreApproved(CancelEvidence.GATEWAY_CANCEL_REJECTED);
        assertThat(card.canceledAmount()).isEqualTo(Money.ZERO);
    }

    private static final String CARD_ONLY = "CARD Leg에서만 할 수 있습니다";

    @Test
    void pointLegRejectsCardAttemptAssignment() {
        PaymentLeg point = pointLeg();
        assertThatThrownBy(() -> point.assignActiveAttempt(100L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(CARD_ONLY);
        assertThat(point.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(point.activeAttemptId()).isNull();

        // 상태 조건에 걸리는 Leg도 수단 검사가 먼저 거부한다
        point.approvePoint();
        assertThatThrownBy(() -> point.assignActiveAttempt(100L)).hasMessageStartingWith(CARD_ONLY);
        assertThat(point.status()).isEqualTo(LegStatus.APPROVED);
        assertThat(point.activeAttemptId()).isNull();
    }

    @Test
    void pointLegRejectsCardApprove() {
        PaymentLeg point = pointLeg();
        assertThatThrownBy(point::approve)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(CARD_ONLY);
        assertThat(point.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(point.activeAttemptId()).isNull();
    }

    @Test
    void completeCancelAccumulatesAndClosesAtFullAmount() {
        PaymentLeg card = approvedLeg();
        card.startCancel(200L);
        card.completeCancel(Money.won(30_000));
        assertThat(card.status()).isEqualTo(LegStatus.APPROVED);
        assertThat(card.canceledAmount()).isEqualTo(Money.won(30_000));

        card.startCancel(201L);
        assertThatThrownBy(() -> card.completeCancel(Money.won(50_001))).isInstanceOf(IllegalStateException.class);
        assertThat(card.status()).isEqualTo(LegStatus.CANCELING);
        assertThat(card.canceledAmount()).isEqualTo(Money.won(30_000));

        card.completeCancel(Money.won(50_000));
        assertThat(card.status()).isEqualTo(LegStatus.CANCELED);
        assertThat(card.canceledAmount()).isEqualTo(Money.won(80_000));
    }

    @Test
    void completeCancelRequiresCancelingCardAndPositiveShare() {
        PaymentLeg approved = approvedLeg();
        assertThatThrownBy(() -> approved.completeCancel(Money.won(1))).isInstanceOf(IllegalStateException.class);
        approved.startCancel(200L);
        assertThatThrownBy(() -> approved.completeCancel(Money.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThat(approved.canceledAmount()).isEqualTo(Money.ZERO);

        PaymentLeg point = pointLeg();
        point.approvePoint();
        assertThatThrownBy(() -> point.completeCancel(Money.won(1))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cancelPointAccumulatesAndClosesAtFullAmount() {
        PaymentLeg point = pointLeg();
        assertThatThrownBy(() -> point.cancelPoint(Money.won(1))).isInstanceOf(IllegalStateException.class);
        point.approvePoint();

        point.cancelPoint(Money.won(5_000));
        assertThat(point.status()).isEqualTo(LegStatus.APPROVED);
        assertThat(point.canceledAmount()).isEqualTo(Money.won(5_000));

        assertThatThrownBy(() -> point.cancelPoint(Money.won(15_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> point.cancelPoint(Money.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThat(point.canceledAmount()).isEqualTo(Money.won(5_000));

        point.cancelPoint(Money.won(15_000));
        assertThat(point.status()).isEqualTo(LegStatus.CANCELED);
        assertThat(point.canceledAmount()).isEqualTo(Money.won(20_000));
        assertThatThrownBy(() -> point.cancelPoint(Money.won(1))).isInstanceOf(IllegalStateException.class);

        PaymentLeg card = approvedLeg();
        assertThatThrownBy(() -> card.cancelPoint(Money.won(1))).isInstanceOf(IllegalStateException.class);
    }
}
