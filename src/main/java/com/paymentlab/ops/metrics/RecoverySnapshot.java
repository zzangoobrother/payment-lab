package com.paymentlab.ops.metrics;

import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.domain.RecoveryTask;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 복구 작업의 적체와 장기 미확정(설계 5.7). 읽기만 하고 잠그지 않는다. */
@Component
public class RecoverySnapshot implements SnapshotGroup {

    /** 행이 없어도 0으로 내는 작업 유형. */
    private static final List<String> TASK_TYPES = List.of(RecoveryTask.INQUIRE_AUTHORIZATION,
            RecoveryTask.INQUIRE_CANCELLATION, RecoveryTask.SEND_COMPENSATION_CANCEL);
    private static final List<String> STATES = List.of("PENDING", "PARKED");

    private final SnapshotJdbc jdbc;
    private final Duration alertAfter;
    private final MultiGauge tasks;
    private final MultiGauge overdue;
    private final MultiGauge overdueAge;
    private final MultiGauge unresolvedAge;
    private final MultiGauge unresolvedLong;

    public RecoverySnapshot(SnapshotJdbc jdbc, MeterRegistry registry, RecoveryProperties properties) {
        this.jdbc = jdbc;
        this.alertAfter = properties.alertAfter();
        this.tasks = MultiGauge.builder("payment.recovery.tasks")
                .description("상태별 복구 작업 수")
                .register(registry);
        this.overdue = MultiGauge.builder("payment.recovery.overdue")
                .description("실행 시각이 지났고 선점되지 않은 복구 작업 수")
                .register(registry);
        this.overdueAge = MultiGauge.builder("payment.recovery.overdue.age.max")
                .description("가장 오래 밀린 복구 작업의 지연 시간")
                .baseUnit("seconds")
                .register(registry);
        this.unresolvedAge = MultiGauge.builder("payment.recovery.unresolved.age.max")
                .description("가장 오래된 미확정 시도의 나이")
                .baseUnit("seconds")
                .register(registry);
        this.unresolvedLong = MultiGauge.builder("payment.recovery.unresolved.long")
                .description("alert-after 이상 지난 미확정 시도 수")
                .register(registry);
    }

    @Override
    public String name() {
        return "recovery";
    }

    @Override
    public Cadence cadence() {
        return Cadence.FAST;
    }

    @Override
    public void refresh(Instant now) {
        Map<List<String>, Long> counts = new HashMap<>();
        Set<String> types = new LinkedHashSet<>(TASK_TYPES);
        jdbc.template().query("""
                SELECT task_type, state, COUNT(*) FROM recovery_task
                WHERE state IN ('PENDING', 'PARKED') GROUP BY task_type, state""", rs -> {
            types.add(rs.getString(1));
            counts.put(List.of(rs.getString(1), rs.getString(2)), rs.getLong(3));
        });
        // 조건은 선점 후보를 고르는 claimNextDue와 같다
        Map<String, Aged> late = aged(now, """
                SELECT task_type, COUNT(*), MIN(next_run_at) FROM recovery_task
                WHERE state = 'PENDING' AND next_run_at <= ? AND (lease_until IS NULL OR lease_until < ?)
                GROUP BY task_type""", SnapshotJdbc.utc(now), SnapshotJdbc.utc(now));
        Map<String, Aged> unresolved = aged(now, """
                SELECT t.task_type, SUM(a.created_at <= ?), MIN(a.created_at)
                FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id
                WHERE t.state IN ('PENDING', 'PARKED') AND a.status IN ('SENDING', 'UNKNOWN')
                GROUP BY t.task_type""", SnapshotJdbc.utc(now.minus(alertAfter)));
        types.addAll(late.keySet());
        types.addAll(unresolved.keySet());

        List<MultiGauge.Row<?>> taskRows = new ArrayList<>();
        List<MultiGauge.Row<?>> overdueRows = new ArrayList<>();
        List<MultiGauge.Row<?>> overdueAgeRows = new ArrayList<>();
        List<MultiGauge.Row<?>> unresolvedAgeRows = new ArrayList<>();
        List<MultiGauge.Row<?>> unresolvedLongRows = new ArrayList<>();
        for (String type : types) {
            Tags tags = Tags.of("task_type", type);
            for (String state : STATES) {
                taskRows.add(MultiGauge.Row.of(tags.and("state", state),
                        counts.getOrDefault(List.of(type, state), 0L)));
            }
            Aged lateTasks = late.getOrDefault(type, Aged.NONE);
            Aged unresolvedTasks = unresolved.getOrDefault(type, Aged.NONE);
            overdueRows.add(MultiGauge.Row.of(tags, lateTasks.count()));
            overdueAgeRows.add(MultiGauge.Row.of(tags, lateTasks.maxAgeSeconds()));
            unresolvedAgeRows.add(MultiGauge.Row.of(tags, unresolvedTasks.maxAgeSeconds()));
            unresolvedLongRows.add(MultiGauge.Row.of(tags, unresolvedTasks.count()));
        }
        tasks.register(taskRows, true);
        overdue.register(overdueRows, true);
        overdueAge.register(overdueAgeRows, true);
        unresolvedAge.register(unresolvedAgeRows, true);
        unresolvedLong.register(unresolvedLongRows, true);
    }

    /** 유형별 건수와 가장 오래된 시각의 나이. */
    private record Aged(long count, double maxAgeSeconds) {
        static final Aged NONE = new Aged(0, 0);
    }

    /** 첫 컬럼은 작업 유형, 둘째는 건수, 셋째는 가장 이른 시각이다. */
    private Map<String, Aged> aged(Instant now, String sql, Object... args) {
        Map<String, Aged> result = new HashMap<>();
        jdbc.template().query(sql, rs -> {
            result.put(rs.getString(1), new Aged(rs.getLong(2), ageSeconds(rs, now)));
        }, args);
        return result;
    }

    private static double ageSeconds(ResultSet rs, Instant now) throws SQLException {
        Instant oldest = rs.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC);
        return Duration.between(oldest, now).toMillis() / 1000.0;
    }
}
