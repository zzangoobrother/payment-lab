package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PaymentAttemptTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static PaymentAttempt sending() {
        return PaymentAttempt.authorizeSending(10L, "MOCKPG", "mr-1", Money.won(80000), NOW);
    }

    @Test
    void leaseExistsOnlyWhileSending() {
        PaymentAttempt attempt = sending();
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SENDING);
        assertThat(attempt.operation()).isEqualTo("AUTHORIZE");
        assertThat(attempt.attemptNo()).isEqualTo(1);
        assertThat(attempt.leaseUntil()).isEqualTo(NOW.plusSeconds(10));
        assertThat(attempt.nextCheckAt()).isNull();

        attempt.markSucceeded("tx-1");
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isNull();

        PaymentAttempt rejected = sending();
        rejected.markRejected();
        assertThat(rejected.leaseUntil()).isNull();
    }

    private static void assertStillSending(PaymentAttempt attempt) {
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SENDING);
        assertThat(attempt.leaseUntil()).isEqualTo(NOW.plusSeconds(10));
        assertThat(attempt.nextCheckAt()).isNull();
        assertThat(attempt.extTxId()).isNull();
    }

    @Test
    void rejectsMissingExtTxId() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markSucceeded(null)).isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);
    }

    @Test
    void rejectsBlankExtTxId() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markSucceeded("  ")).isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);
    }

    @Test
    void rejectsTooLongExtTxId() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markSucceeded("x".repeat(65)))
                .isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);

        PaymentAttempt ok = sending();
        ok.markSucceeded("x".repeat(64));
        assertThat(ok.status()).isEqualTo(AttemptStatus.SUCCEEDED);
    }

    @Test
    void unknownRequiresNextCheckAt() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markUnknown(null)).isInstanceOf(NullPointerException.class);
        assertStillSending(attempt);
    }

    @Test
    void unknownCanBecomeRejected() {
        PaymentAttempt attempt = sending();
        attempt.markUnknown(NOW.plusSeconds(30));
        attempt.markRejected();
        assertThat(attempt.status()).isEqualTo(AttemptStatus.REJECTED);
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isNull();
    }

    @Test
    void rejectsZeroAmount() {
        assertThatThrownBy(() -> PaymentAttempt.authorizeSending(10L, "MOCKPG", "mr-1", Money.ZERO, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sendingToUnknownToSucceeded() {
        PaymentAttempt attempt = sending();
        Instant next = NOW.plusSeconds(30);
        attempt.markUnknown(next);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isEqualTo(next);

        attempt.markSucceeded("tx-1");
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SUCCEEDED);
        assertThat(attempt.extTxId()).isEqualTo("tx-1");
        assertThat(attempt.nextCheckAt()).isNull();
    }

    @Test
    void unknownCannotGoBackToSending() {
        PaymentAttempt attempt = sending();
        attempt.markUnknown(NOW.plusSeconds(30));
        // SENDING으로 되돌리는 전이는 API로 존재하지 않으며, UNKNOWN 재진입도 거부된다
        assertThatThrownBy(() -> attempt.markUnknown(NOW.plusSeconds(60)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(attempt.nextCheckAt()).isEqualTo(NOW.plusSeconds(30));
        assertThat(attempt.leaseUntil()).isNull();
    }

    @Test
    void succeededCannotBeRejected() {
        PaymentAttempt attempt = sending();
        attempt.markSucceeded("tx-1");
        assertThatThrownBy(attempt::markRejected).isInstanceOf(IllegalStateException.class);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SUCCEEDED);
        assertThat(attempt.extTxId()).isEqualTo("tx-1");
    }
}
