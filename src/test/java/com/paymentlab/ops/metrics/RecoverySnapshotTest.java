package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestTime;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** 복구 적체 집계(설계 5.7). 묶음은 테스트마다 새 레지스트리로 직접 만든다. */
class RecoverySnapshotTest extends RecoveryScenarios {

    private static final String AUTHORIZATION = "INQUIRE_AUTHORIZATION";
    private static final String TASKS = "payment.recovery.tasks";
    private static final String OVERDUE = "payment.recovery.overdue";
    private static final String OVERDUE_AGE = "payment.recovery.overdue.age.max";
    private static final String UNRESOLVED_AGE = "payment.recovery.unresolved.age.max";
    private static final String UNRESOLVED_LONG = "payment.recovery.unresolved.long";
    private static final Instant NOW = TestTime.BASE_TIME;

    @Autowired
    private DataSource dataSource;
    @Autowired
    private RecoveryProperties properties;

    private SimpleMeterRegistry registry;
    private RecoverySnapshot snapshot;

    @BeforeEach
    void createSnapshot() {
        registry = new SimpleMeterRegistry();
        snapshot = new RecoverySnapshot(new SnapshotJdbc(dataSource), registry, properties);
    }

    private double value(String name, String taskType) {
        return MeterProbe.gauge(registry, name, "task_type", taskType).orElseThrow();
    }

    private double tasks(String state) {
        return MeterProbe.gauge(registry, TASKS, "task_type", AUTHORIZATION, "state", state).orElseThrow();
    }

    private void updateTask(long attemptId, String assignments, Object... args) {
        Object[] all = new Object[args.length + 1];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = attemptId;
        jdbcTemplate.update("UPDATE recovery_task SET " + assignments + " WHERE attempt_id = ?", all);
    }

    private void updateAttempt(long attemptId, String status, Instant createdAt) {
        // UNKNOWN은 next_check_at이 있어야 한다(chk_payment_attempt_unknown_next_check)
        jdbcTemplate.update("UPDATE payment_attempt SET status = ?, created_at = ?, next_check_at = ? WHERE id = ?",
                status, SnapshotJdbc.utc(createdAt), SnapshotJdbc.utc(NOW), attemptId);
    }

    @Test
    void emptyDatabaseReportsZeros() {
        snapshot.refresh(NOW);

        for (String type : List.of(AUTHORIZATION, "INQUIRE_CANCELLATION", "SEND_COMPENSATION_CANCEL")) {
            for (String state : List.of("PENDING", "PARKED")) {
                assertThat(MeterProbe.gauge(registry, TASKS, "task_type", type, "state", state)).hasValue(0);
            }
            for (String name : List.of(OVERDUE, OVERDUE_AGE, UNRESOLVED_AGE, UNRESOLVED_LONG)) {
                assertThat(MeterProbe.gauge(registry, name, "task_type", type)).as(name).hasValue(0);
            }
        }
    }

    @Test
    void freshPaymentIsPendingButNotOverdue() {
        prepareSending("O-1", "mock-approve");

        snapshot.refresh(NOW);

        assertThat(tasks("PENDING")).isEqualTo(1);
        assertThat(value(OVERDUE, AUTHORIZATION)).isZero();
    }

    @Test
    void overdueExcludesLeasedTasks() {
        Sending leased = prepareSending("O-1", "mock-approve");
        Sending free = prepareSending("O-2", "mock-approve");
        for (Sending sending : List.of(leased, free)) {
            updateTask(sending.attemptId(), "next_run_at = ?", SnapshotJdbc.utc(NOW.minusSeconds(90)));
        }
        updateTask(leased.attemptId(), "lease_owner = 'w', lease_until = ?", SnapshotJdbc.utc(NOW.plusSeconds(10)));

        snapshot.refresh(NOW);

        assertThat(value(OVERDUE, AUTHORIZATION)).isEqualTo(1);
        assertThat(value(OVERDUE_AGE, AUTHORIZATION)).isEqualTo(90);

        snapshot.refresh(NOW.plus(Duration.ofSeconds(11)));

        assertThat(value(OVERDUE, AUTHORIZATION)).isEqualTo(2);
    }

    @Test
    void unresolvedLongUsesAlertAfter() {
        Sending sending = prepareSending("O-1", "mock-approve");
        updateAttempt(sending.attemptId(), "SENDING", NOW.minus(Duration.ofMinutes(30).minusSeconds(1)));

        snapshot.refresh(NOW);

        assertThat(value(UNRESOLVED_LONG, AUTHORIZATION)).isZero();

        updateAttempt(sending.attemptId(), "SENDING", NOW.minus(Duration.ofMinutes(30)));
        snapshot.refresh(NOW);

        assertThat(value(UNRESOLVED_LONG, AUTHORIZATION)).isEqualTo(1);
        assertThat(value(UNRESOLVED_AGE, AUTHORIZATION)).isEqualTo(1800);
    }

    @Test
    void parkedUnresolvedCountsButRejectedDoesNot() {
        Sending unknown = prepareSending("O-1", "mock-approve");
        Sending rejected = prepareSending("O-2", "mock-approve");
        // 격리 상태는 parked_at이 있어야 한다(chk_recovery_task_parked)
        for (Sending sending : List.of(unknown, rejected)) {
            updateTask(sending.attemptId(), "state = 'PARKED', parked_at = ?", SnapshotJdbc.utc(NOW));
        }
        updateAttempt(unknown.attemptId(), "UNKNOWN", NOW.minus(Duration.ofHours(1)));
        updateAttempt(rejected.attemptId(), "REJECTED", NOW.minus(Duration.ofHours(2)));

        snapshot.refresh(NOW);

        assertThat(tasks("PARKED")).isEqualTo(2);
        assertThat(value(UNRESOLVED_AGE, AUTHORIZATION)).isEqualTo(3600);
        assertThat(value(UNRESOLVED_LONG, AUTHORIZATION)).isEqualTo(1);
    }

    @Test
    void attemptCreatedAfterNowHasZeroAge() {
        Sending sending = prepareSending("O-1", "mock-approve");
        updateAttempt(sending.attemptId(), "SENDING", NOW.plusSeconds(5));

        snapshot.refresh(NOW);

        assertThat(value(UNRESOLVED_AGE, AUTHORIZATION)).isZero();
    }

    /** 마지막 쿼리만 실패해도 앞 쿼리의 값으로 게이지를 바꾸지 않는다. */
    @Test
    void failureKeepsLastValueThenRecovers() {
        AtomicInteger allowed = new AtomicInteger(Integer.MAX_VALUE);
        AtomicInteger refused = new AtomicInteger();
        DataSource limited = new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                if (allowed.getAndDecrement() <= 0) {
                    refused.incrementAndGet();
                    throw new SQLException("연결 실패");
                }
                return super.getConnection();
            }
        };
        var refresher = new MetricsSnapshotRefresher(
                List.of(new RecoverySnapshot(new SnapshotJdbc(limited), registry, properties)),
                registry, testTime.clock());
        prepareSending("O-1", "mock-approve");
        refresher.refresh(Cadence.FAST);
        double firstSuccess = lastSuccess();
        assertThat(tasks("PENDING")).isEqualTo(1);

        prepareSending("O-2", "mock-approve");
        testTime.advance(Duration.ofSeconds(15));
        // 집계의 쿼리 셋 가운데 앞의 둘만 성공한다
        allowed.set(2);
        refresher.refresh(Cadence.FAST);

        assertThat(refused.get()).isEqualTo(1);
        assertThat(tasks("PENDING")).isEqualTo(1);
        assertThat(lastSuccess()).isEqualTo(firstSuccess);

        allowed.set(Integer.MAX_VALUE);
        refresher.refresh(Cadence.FAST);

        assertThat(tasks("PENDING")).isEqualTo(2);
        assertThat(lastSuccess()).isEqualTo(firstSuccess + 15);
    }

    private double lastSuccess() {
        return MeterProbe.gauge(registry, "payment.metrics.snapshot.last.success", "group", "recovery").orElseThrow();
    }

    @Test
    void unknownTaskTypeIsReportedUntilItDisappears() {
        Sending sending = prepareSending("O-1", "mock-approve");
        updateTask(sending.attemptId(), "task_type = 'LEGACY_TYPE'");

        snapshot.refresh(NOW);

        assertThat(MeterProbe.gauge(registry, TASKS, "task_type", "LEGACY_TYPE", "state", "PENDING")).hasValue(1);

        updateTask(sending.attemptId(), "state = 'DONE'");
        snapshot.refresh(NOW);

        assertThat(registry.find(TASKS).tags("task_type", "LEGACY_TYPE").gauges()).isEmpty();
    }
}
