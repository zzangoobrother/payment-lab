package com.paymentlab.ops.metrics;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * InnoDB 행 잠금 대기(설계 5.6). MySQL 서버 전체의 값이라, 같은 서버를 쓰는 다른 DB의 대기도 섞인다.
 * 누적 값은 MySQL이 재시작해 줄어도 그대로 낸다.
 */
@Component
public class DbLockSnapshot implements SnapshotGroup {

    private final SnapshotJdbc jdbc;
    private final AtomicLong waits = new AtomicLong();
    private final AtomicLong timeMillis = new AtomicLong();
    private final AtomicLong currentWaits = new AtomicLong();

    public DbLockSnapshot(SnapshotJdbc jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        FunctionCounter.builder("mysql.row.lock.waits", waits, AtomicLong::get)
                .description("행 잠금을 기다린 누적 횟수(서버 전체)")
                .register(registry);
        FunctionCounter.builder("mysql.row.lock.time", timeMillis, AtomicLong::get)
                .description("행 잠금을 기다린 누적 시간(서버 전체)")
                .baseUnit("milliseconds")
                .register(registry);
        Gauge.builder("mysql.row.lock.current.waits", currentWaits, AtomicLong::get)
                .description("지금 행 잠금을 기다리는 수(서버 전체)")
                .register(registry);
    }

    @Override
    public String name() {
        return "db_lock";
    }

    @Override
    public Cadence cadence() {
        return Cadence.FAST;
    }

    @Override
    public void refresh(Instant now) {
        Map<String, Long> status = new HashMap<>();
        jdbc.template().query("""
                SHOW GLOBAL STATUS WHERE Variable_name IN
                ('Innodb_row_lock_waits', 'Innodb_row_lock_time', 'Innodb_row_lock_current_waits')""", rs -> {
            status.put(rs.getString(1), rs.getLong(2));
        });
        long newWaits = status.get("Innodb_row_lock_waits");
        long newTime = status.get("Innodb_row_lock_time");
        long newCurrentWaits = status.get("Innodb_row_lock_current_waits");
        waits.set(newWaits);
        timeMillis.set(newTime);
        currentWaits.set(newCurrentWaits);
    }
}
