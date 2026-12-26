package com.paymentlab.ops.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** 포인트 잔액과 예약(설계 5.7). 읽기만 하고 잠그지 않는다. */
@Component
public class PointSnapshot implements SnapshotGroup {

    private final SnapshotJdbc jdbc;
    private final MultiGauge balance;
    private final MultiGauge reserved;
    private final MultiGauge held;
    private final MultiGauge heldAge;

    public PointSnapshot(SnapshotJdbc jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.balance = MultiGauge.builder("point.balance")
                .description("전체 계정의 포인트 잔액 합")
                .register(registry);
        this.reserved = MultiGauge.builder("point.reserved")
                .description("전체 계정의 포인트 예약 합")
                .register(registry);
        this.held = MultiGauge.builder("point.reservations.held")
                .description("HELD 예약 수")
                .register(registry);
        this.heldAge = MultiGauge.builder("point.reservations.held.age.max")
                .description("가장 오래된 HELD 예약의 나이")
                .baseUnit("seconds")
                .register(registry);
    }

    @Override
    public String name() {
        return "point";
    }

    @Override
    public Cadence cadence() {
        return Cadence.SLOW;
    }

    @Override
    public void refresh(Instant now) {
        List<BigDecimal> sums = new ArrayList<>();
        jdbc.template().query(
                "SELECT COALESCE(SUM(balance), 0), COALESCE(SUM(reserved), 0) FROM point_account", rs -> {
                    sums.add(rs.getBigDecimal(1));
                    sums.add(rs.getBigDecimal(2));
                });
        List<Long> heldCount = new ArrayList<>();
        List<Double> oldestAge = new ArrayList<>();
        jdbc.template().query("SELECT COUNT(*), MIN(created_at) FROM point_reservation WHERE status = 'HELD'", rs -> {
            heldCount.add(rs.getLong(1));
            LocalDateTime oldest = rs.getObject(2, LocalDateTime.class);
            // 커밋이 now를 읽은 뒤였거나 인스턴스의 시계가 달라도 음수를 내지 않는다
            oldestAge.add(oldest == null ? 0
                    : Math.max(0, Duration.between(oldest.toInstant(ZoneOffset.UTC), now).toMillis()) / 1000.0);
        });

        set(balance, sums.get(0));
        set(reserved, sums.get(1));
        set(held, heldCount.getFirst());
        set(heldAge, oldestAge.getFirst());
    }

    private static void set(MultiGauge gauge, Number value) {
        gauge.register(List.of(MultiGauge.Row.of(Tags.empty(), value)), true);
    }
}
