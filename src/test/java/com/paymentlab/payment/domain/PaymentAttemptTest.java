package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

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

        attempt.markSucceeded("tx-1", NOW);
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isNull();

        PaymentAttempt rejected = sending();
        rejected.markRejected(NOW);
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
        assertThatThrownBy(() -> attempt.markSucceeded(null, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);
    }

    @Test
    void rejectsBlankExtTxId() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markSucceeded("  ", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);
    }

    @Test
    void rejectsTooLongExtTxId() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markSucceeded("x".repeat(65), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertStillSending(attempt);

        PaymentAttempt ok = sending();
        ok.markSucceeded("x".repeat(64), NOW);
        assertThat(ok.status()).isEqualTo(AttemptStatus.SUCCEEDED);
    }

    @Test
    void unknownRequiresNextCheckAt() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.markUnknown(NOW, null)).isInstanceOf(NullPointerException.class);
        assertStillSending(attempt);
    }

    @Test
    void unknownCanBecomeRejected() {
        PaymentAttempt attempt = sending();
        attempt.markUnknown(NOW, NOW.plusSeconds(30));
        attempt.markRejected(NOW);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.REJECTED);
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isNull();
    }

    @Test
    void transitionsUpdateUpdatedAt() {
        Instant later = NOW.plusSeconds(7);

        PaymentAttempt succeeded = sending();
        succeeded.markSucceeded("tx-1", later);
        assertThat(succeeded.updatedAt()).isEqualTo(later);

        PaymentAttempt rejected = sending();
        rejected.markRejected(later);
        assertThat(rejected.updatedAt()).isEqualTo(later);

        PaymentAttempt unknown = sending();
        unknown.markUnknown(later, later.plusSeconds(5));
        assertThat(unknown.updatedAt()).isEqualTo(later);
    }

    @Test
    void rejectedTransitionKeepsUpdatedAt() {
        PaymentAttempt attempt = sending();
        attempt.markSucceeded("tx-1", NOW.plusSeconds(1));
        assertThatThrownBy(() -> attempt.markRejected(NOW.plusSeconds(9))).isInstanceOf(IllegalStateException.class);
        assertThat(attempt.updatedAt()).isEqualTo(NOW.plusSeconds(1));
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
        attempt.markUnknown(NOW, next);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(attempt.leaseUntil()).isNull();
        assertThat(attempt.nextCheckAt()).isEqualTo(next);

        attempt.markSucceeded("tx-1", NOW);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SUCCEEDED);
        assertThat(attempt.extTxId()).isEqualTo("tx-1");
        assertThat(attempt.nextCheckAt()).isNull();
    }

    @Test
    void unknownCannotGoBackToSending() {
        PaymentAttempt attempt = sending();
        attempt.markUnknown(NOW, NOW.plusSeconds(30));
        // SENDING으로 되돌리는 전이는 API로 존재하지 않으며, UNKNOWN 재진입도 거부된다
        assertThatThrownBy(() -> attempt.markUnknown(NOW, NOW.plusSeconds(60)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(attempt.nextCheckAt()).isEqualTo(NOW.plusSeconds(30));
        assertThat(attempt.leaseUntil()).isNull();
    }

    @Test
    void succeededCannotBeRejected() {
        PaymentAttempt attempt = sending();
        attempt.markSucceeded("tx-1", NOW);
        assertThatThrownBy(() -> attempt.markRejected(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(attempt.status()).isEqualTo(AttemptStatus.SUCCEEDED);
        assertThat(attempt.extTxId()).isEqualTo("tx-1");
    }

    private static PaymentAttempt legacy(PaymentAttempt attempt) {
        // LEGACY는 V3 기본값으로만 생기므로 테스트에서만 필드를 직접 바꾼다
        ReflectionTestUtils.setField(attempt, "gatewayContract", GatewayContract.LEGACY);
        return attempt;
    }

    @Test
    void newAttemptIsWindowedAndMicrosTruncated() {
        Instant nanos = Instant.parse("2026-12-14T00:00:00.123456789Z");
        PaymentAttempt attempt = PaymentAttempt.authorizeSending(10L, "MOCKPG", "mr-1", Money.won(80000), nanos);
        assertThat(attempt.gatewayContract()).isEqualTo(GatewayContract.WINDOWED);
        assertThat(attempt.createdAt()).isEqualTo(Instant.parse("2026-12-14T00:00:00.123456Z"));
        assertThat(attempt.createdAt().getNano()).isEqualTo(123_456_000);
        assertThat(attempt.leaseUntil()).isEqualTo(attempt.createdAt().plusSeconds(10));
        assertThat(attempt.leaseUntil().getNano()).isEqualTo(123_456_000);
    }

    @Test
    void notSentOnlyFromSendingOrUnknown() {
        PaymentAttempt fromSending = sending();
        fromSending.markNotSent(NOW.plusSeconds(1));
        assertThat(fromSending.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(fromSending.leaseUntil()).isNull();
        assertThat(fromSending.nextCheckAt()).isNull();
        assertThat(fromSending.updatedAt()).isEqualTo(NOW.plusSeconds(1));

        PaymentAttempt fromUnknown = sending();
        fromUnknown.markUnknown(NOW, NOW.plusSeconds(30));
        fromUnknown.markNotSent(NOW.plusSeconds(2));
        assertThat(fromUnknown.status()).isEqualTo(AttemptStatus.NOT_SENT);
        assertThat(fromUnknown.nextCheckAt()).isNull();

        PaymentAttempt succeeded = sending();
        succeeded.markSucceeded("tx-1", NOW);
        assertThatThrownBy(() -> succeeded.markNotSent(NOW)).isInstanceOf(IllegalStateException.class);
        PaymentAttempt rejected = sending();
        rejected.markRejected(NOW);
        assertThatThrownBy(() -> rejected.markNotSent(NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fromSending.markNotSent(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void legacyAttemptCannotBeMarkedNotSent() {
        PaymentAttempt legacySending = legacy(sending());
        assertThatThrownBy(() -> legacySending.markNotSent(NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class);
        assertStillSending(legacySending);
        assertThat(legacySending.updatedAt()).isEqualTo(NOW);

        PaymentAttempt legacyUnknown = legacy(sending());
        Instant next = NOW.plusSeconds(30);
        legacyUnknown.markUnknown(NOW, next);
        assertThatThrownBy(() -> legacyUnknown.markNotSent(NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(legacyUnknown.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(legacyUnknown.leaseUntil()).isNull();
        assertThat(legacyUnknown.nextCheckAt()).isEqualTo(next);
        assertThat(legacyUnknown.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void rescheduleOnlyFromUnknown() {
        PaymentAttempt attempt = sending();
        assertThatThrownBy(() -> attempt.rescheduleCheck(NOW, NOW.plusSeconds(60)))
                .isInstanceOf(IllegalStateException.class);
        assertStillSending(attempt);

        attempt.markUnknown(NOW, NOW.plusSeconds(30));
        attempt.rescheduleCheck(NOW.plusSeconds(31), NOW.plusSeconds(90));
        assertThat(attempt.status()).isEqualTo(AttemptStatus.UNKNOWN);
        assertThat(attempt.nextCheckAt()).isEqualTo(NOW.plusSeconds(90));
        assertThat(attempt.updatedAt()).isEqualTo(NOW.plusSeconds(31));
        assertThatThrownBy(() -> attempt.rescheduleCheck(NOW, null)).isInstanceOf(NullPointerException.class);
    }
}
