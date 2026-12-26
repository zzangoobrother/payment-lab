package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestTime;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 포인트 잔액과 예약의 집계(설계 5.7). */
class PointSnapshotTest extends RecoveryScenarios {

    private static final Instant NOW = TestTime.BASE_TIME;

    @Autowired
    private DataSource dataSource;

    private SimpleMeterRegistry registry;
    private PointSnapshot snapshot;

    @BeforeEach
    void createSnapshot() {
        registry = new SimpleMeterRegistry();
        snapshot = new PointSnapshot(new SnapshotJdbc(dataSource), registry);
    }

    private double value(String name) {
        return MeterProbe.gauge(registry, name).orElseThrow();
    }

    /** 카드와 포인트로 결제해 CONFIRMED 예약 하나를 만든다. */
    private void payWithPoints(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT + 20_000);
        paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))), "mock-approve"));
    }

    private void updateReservation(long id, String status, Instant createdAt) {
        jdbcTemplate.update("UPDATE point_reservation SET status = ?, created_at = ? WHERE id = ?",
                status, SnapshotJdbc.utc(createdAt), id);
    }

    @Test
    void balancesAndHeldReservations() {
        testPoints.earn(1L, 100_000, NOW.plus(Duration.ofDays(30)));
        testPoints.earn(2L, 100_000, NOW.plus(Duration.ofDays(30)));
        for (String orderRef : List.of("O-1", "O-2", "O-3")) {
            payWithPoints(orderRef);
        }
        List<Long> reservations = jdbcTemplate.queryForList("SELECT id FROM point_reservation ORDER BY id",
                Long.class);
        updateReservation(reservations.get(0), "HELD", NOW.minusSeconds(90));
        updateReservation(reservations.get(1), "HELD", NOW.minusSeconds(30));
        updateReservation(reservations.get(2), "CONFIRMED", NOW.minusSeconds(900));
        jdbcTemplate.update("UPDATE point_account SET balance = 5000, reserved = 1000 WHERE member_id = 1");
        jdbcTemplate.update("UPDATE point_account SET balance = 700, reserved = 200 WHERE member_id = 2");

        snapshot.refresh(NOW);

        assertThat(value("point.balance")).isEqualTo(5_700);
        assertThat(value("point.reserved")).isEqualTo(1_200);
        assertThat(value("point.reservations.held")).isEqualTo(2);
        assertThat(value("point.reservations.held.age.max")).isEqualTo(90);
    }

    @Test
    void emptyDatabaseReportsZeros() {
        snapshot.refresh(NOW);

        for (String name : List.of("point.balance", "point.reserved", "point.reservations.held",
                "point.reservations.held.age.max")) {
            assertThat(value(name)).as(name).isZero();
        }
    }
}
