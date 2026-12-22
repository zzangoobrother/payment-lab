package com.paymentlab.point.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PointReservationTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");

    private static PointReservation held() {
        return PointReservation.hold(10L, 1L, Money.won(5_000), NOW);
    }

    @Test
    void holdExpiresAfterThirtyMinutes() {
        PointReservation reservation = held();

        assertThat(reservation.status()).isEqualTo(PointReservationStatus.HELD);
        assertThat(reservation.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
    }

    @Test
    void heldToConfirmedThenRestored() {
        PointReservation reservation = held();

        assertThat(reservation.confirm(NOW.plusSeconds(1))).isTrue();
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.CONFIRMED);
        assertThat(reservation.restore(NOW.plusSeconds(2))).isTrue();
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.RESTORED);
        assertThat(reservation.restore(NOW.plusSeconds(3))).isFalse();
        assertThat(reservation.updatedAt()).isEqualTo(NOW.plusSeconds(2));
    }

    @Test
    void confirmTwiceIsNoOp() {
        PointReservation reservation = held();
        reservation.confirm(NOW.plusSeconds(1));

        assertThat(reservation.confirm(NOW.plusSeconds(2))).isFalse();
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.CONFIRMED);
        assertThat(reservation.updatedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void releasedCannotBeConfirmed() {
        PointReservation reservation = held();
        assertThat(reservation.release(NOW)).isTrue();
        assertThat(reservation.release(NOW)).isFalse();

        assertThatThrownBy(() -> reservation.confirm(NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservation.restore(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.RELEASED);
    }

    @Test
    void heldCannotBeRestored() {
        PointReservation reservation = held();

        assertThatThrownBy(() -> reservation.restore(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.HELD);
    }

    @Test
    void confirmedCannotBeReleased() {
        PointReservation reservation = held();
        reservation.confirm(NOW);

        assertThatThrownBy(() -> reservation.release(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(reservation.status()).isEqualTo(PointReservationStatus.CONFIRMED);
    }
}
