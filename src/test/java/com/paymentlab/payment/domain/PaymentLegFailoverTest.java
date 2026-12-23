package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 우회 전용 활성 시도 교체의 조건과 불변성. */
class PaymentLegFailoverTest {

    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");
    private static final String VERSION = "2026-12-20.1";

    private static PaymentAttempt attempt(long legId, long id, int attemptNo, String provider) {
        PaymentAttempt a = PaymentAttempt.authorizeSending(legId, attemptNo, provider, "req-" + id,
                Money.won(1000), VERSION, NOW);
        ReflectionTestUtils.setField(a, "id", id);
        return a;
    }

    private static PaymentLeg legWithActive(long activeId) {
        PaymentLeg leg = PaymentLeg.start(1L, PaymentMethod.CARD, Money.won(1000));
        ReflectionTestUtils.setField(leg, "id", 10L);
        leg.assignActiveAttempt(activeId);
        return leg;
    }

    private static PaymentAttempt closedPrevious(NotSentReason reason) {
        PaymentAttempt previous = attempt(10L, 100L, 1, "A");
        previous.markNotSent(reason, NOW);
        return previous;
    }

    @Test
    void switchActiveAttemptForFailoverReplacesActiveId() {
        PaymentLeg leg = legWithActive(100L);
        PaymentAttempt previous = closedPrevious(NotSentReason.CONNECT_FAILED);
        PaymentAttempt next = attempt(10L, 101L, 2, "B");

        leg.switchActiveAttemptForFailover(previous, next);

        assertThat(leg.activeAttemptId()).isEqualTo(101L);
        assertThat(leg.status()).isEqualTo(LegStatus.PROCESSING);
    }

    @Test
    void switchRejectsWrongPreviousId() {
        PaymentLeg leg = legWithActive(999L);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(closedPrevious(NotSentReason.CONNECT_FAILED),
                attempt(10L, 101L, 2, "B"))).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(999L);
    }

    @Test
    void switchRejectsAttemptOfAnotherLeg() {
        PaymentLeg leg = legWithActive(100L);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(closedPrevious(NotSentReason.CONNECT_FAILED),
                attempt(11L, 101L, 2, "B"))).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);

        PaymentAttempt foreignPrevious = attempt(11L, 100L, 1, "A");
        foreignPrevious.markNotSent(NotSentReason.CONNECT_FAILED, NOW);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(foreignPrevious, attempt(10L, 101L, 2, "B")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void switchRejectsPreviousNotClosedOrClosedByConfirmation() {
        PaymentLeg leg = legWithActive(100L);
        PaymentAttempt stillSending = attempt(10L, 100L, 1, "A");
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(stillSending, attempt(10L, 101L, 2, "B")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(
                closedPrevious(NotSentReason.CONFIRMED_NOT_PROCESSED), attempt(10L, 101L, 2, "B")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void switchRejectsNextNotSending() {
        PaymentLeg leg = legWithActive(100L);
        PaymentAttempt next = attempt(10L, 101L, 2, "B");
        next.markRejected(NOW);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(closedPrevious(NotSentReason.CONNECT_FAILED),
                next)).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void switchRejectsNonProcessingLeg() {
        PaymentLeg leg = legWithActive(100L);
        leg.markUnknown();
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(closedPrevious(NotSentReason.CONNECT_FAILED),
                attempt(10L, 101L, 2, "B"))).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void switchRejectsCancelAttemptAsPreviousOrNext() {
        PaymentLeg leg = legWithActive(100L);
        PaymentAttempt cancelPrevious = PaymentAttempt.cancelSending(10L, 1, "A", "c-req", Money.won(1000), NOW);
        ReflectionTestUtils.setField(cancelPrevious, "id", 100L);
        cancelPrevious.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, NOW);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(cancelPrevious, attempt(10L, 101L, 2, "B")))
                .isInstanceOf(IllegalStateException.class);

        PaymentAttempt cancelNext = PaymentAttempt.cancelSending(10L, 2, "B", "c-req2", Money.won(1000), NOW);
        ReflectionTestUtils.setField(cancelNext, "id", 101L);
        assertThatThrownBy(() -> leg.switchActiveAttemptForFailover(closedPrevious(NotSentReason.CONNECT_FAILED),
                cancelNext)).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void assignActiveAttemptStillRejectsSecondAssignment() {
        PaymentLeg leg = legWithActive(100L);
        assertThatThrownBy(() -> leg.assignActiveAttempt(101L)).isInstanceOf(IllegalStateException.class);
        assertThat(leg.activeAttemptId()).isEqualTo(100L);
    }

    @Test
    void pointLegRejectsFailoverSwitch() {
        PaymentLeg point = PaymentLeg.start(1L, PaymentMethod.POINT, Money.won(1000));
        ReflectionTestUtils.setField(point, "id", 10L);
        // POINT Leg에는 활성 시도를 지정할 수 없으므로, 수단 외의 조건을 모두 맞추려고 직접 넣는다
        ReflectionTestUtils.setField(point, "activeAttemptId", 100L);

        assertThatThrownBy(() -> point.switchActiveAttemptForFailover(
                closedPrevious(NotSentReason.CONNECT_FAILED), attempt(10L, 101L, 2, "B")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("CARD Leg에서만 할 수 있습니다");
        assertThat(point.status()).isEqualTo(LegStatus.PROCESSING);
        assertThat(point.activeAttemptId()).isEqualTo(100L);
    }
}
