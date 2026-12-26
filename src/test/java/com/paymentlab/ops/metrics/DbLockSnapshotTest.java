package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.shared.Channel;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** DB 락 집계(설계 5.6). */
class DbLockSnapshotTest extends RecoveryScenarios {

    private static final String LOCK_ORDER = "SELECT * FROM orders WHERE order_ref = 'O-LOCK' FOR UPDATE";

    @Autowired
    private DataSource dataSource;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private double waits() {
        return registry.get("mysql.row.lock.waits").functionCounter().count();
    }

    private double time() {
        return registry.get("mysql.row.lock.time").functionCounter().count();
    }

    private double currentWaits() {
        return MeterProbe.gauge(registry, "mysql.row.lock.current.waits").orElseThrow();
    }

    @Test
    void rowLockWaitIsCounted() throws Exception {
        DbLockSnapshot snapshot = new DbLockSnapshot(new SnapshotJdbc(dataSource), registry);
        testOrders.create("O-LOCK", Channel.ONLINE, AMOUNT);
        snapshot.refresh(testTime.clock().instant());
        double baseWaits = waits();
        double baseTime = time();

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                Connection holder = dataSource.getConnection()) {
            CompletableFuture<Void> waiter;
            holder.setAutoCommit(false);
            try {
                lockOrder(holder);
                waiter = CompletableFuture.runAsync(this::lockOrderAndRollback, executor);
                awaitCurrentWait();

                snapshot.refresh(testTime.clock().instant());

                assertThat(waits()).isGreaterThan(baseWaits);
                assertThat(currentWaits()).isGreaterThanOrEqualTo(1);
            } finally {
                holder.rollback();
                holder.setAutoCommit(true);
            }
            waiter.get(10, TimeUnit.SECONDS);
        }
        snapshot.refresh(testTime.clock().instant());

        assertThat(currentWaits()).isZero();
        assertThat(time()).isGreaterThan(baseTime);
    }

    private static void lockOrder(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeQuery(LOCK_ORDER).close();
        }
    }

    private void lockOrderAndRollback() {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                lockOrder(connection);
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitCurrentWait() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (jdbcTemplate.queryForObject("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_current_waits'",
                (rs, rowNum) -> rs.getLong("Value")) < 1) {
            assertThat(System.nanoTime()).as("행 잠금 대기가 생기지 않았습니다").isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
