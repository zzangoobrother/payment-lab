package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentEntryTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static PaymentAttempt sending() {
        return PaymentAttempt.authorizeSending(10L, "MOCKPG", "mr-1", Money.won(80000), NOW);
    }

    @Test
    void derivesSourceRefFromSuccessfulAttempt() {
        PaymentAttempt attempt = sending();
        ReflectionTestUtils.setField(attempt, "id", 100L);
        attempt.markSucceeded("tx-1", NOW);

        PaymentEntry entry = PaymentEntry.authorized(attempt, NOW);

        assertThat(entry.sourceRef()).isEqualTo("MOCKPG:tx-1");
        assertThat(entry.legId()).isEqualTo(10L);
        assertThat(entry.attemptId()).isEqualTo(100L);
        assertThat(entry.amount()).isEqualTo(Money.won(80000));
        assertThat(entry.action()).isEqualTo("AUTHORIZE");
    }

    @Test
    void rejectsUnsuccessfulAttempt() {
        PaymentAttempt attempt = sending();
        ReflectionTestUtils.setField(attempt, "id", 100L);
        assertThatThrownBy(() -> PaymentEntry.authorized(attempt, NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsUnsavedAttempt() {
        PaymentAttempt attempt = sending();
        attempt.markSucceeded("tx-1", NOW);
        assertThatThrownBy(() -> PaymentEntry.authorized(attempt, NOW))
                .isInstanceOf(IllegalStateException.class);
    }
}
