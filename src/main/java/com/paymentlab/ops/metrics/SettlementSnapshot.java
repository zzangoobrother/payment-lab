package com.paymentlab.ops.metrics;

import com.paymentlab.settlement.application.ScheduleWindow;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.ScheduleDayStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 정산 이슈, 일별 체인, 대사의 상태(설계 5.7). 지금 커밋된 행을 읽기만 한다. 대사가 도중에 실패하면 이슈 값이
 * 일부만 갱신됐을 수 있어 가장 최근 대사의 상태를 함께 낸다.
 */
@Component
public class SettlementSnapshot implements SnapshotGroup {

    private static final Duration RESOLUTION_WINDOW = Duration.ofDays(30);
    private static final Duration EXPIRED_RECENT_WINDOW = Duration.ofDays(3);

    private final SnapshotJdbc jdbc;
    private final BusinessCalendar calendar;
    private final SettlementProperties.Schedule schedule;
    private final MultiGauge issues;
    private final MultiGauge difference;
    private final MultiGauge resolutionAvg;
    private final MultiGauge resolutionCount;
    private final MultiGauge scheduleDays;
    private final MultiGauge expiredRecent;
    private final MultiGauge openAge;
    private final MultiGauge missingDays;
    private final MultiGauge preparedAge;
    private final MultiGauge reconcileLatest;
    private final MultiGauge reconcileLastSuccess;

    @Autowired
    public SettlementSnapshot(SnapshotJdbc jdbc, MeterRegistry registry, BusinessCalendar calendar,
            SettlementProperties properties) {
        this(jdbc, registry, calendar, properties.schedule());
    }

    /** 테스트가 켜진 스케줄로 만든다. */
    public SettlementSnapshot(SnapshotJdbc jdbc, MeterRegistry registry, BusinessCalendar calendar,
            SettlementProperties.Schedule schedule) {
        this.jdbc = jdbc;
        this.calendar = calendar;
        this.schedule = schedule;
        this.issues = MultiGauge.builder("settlement.issues")
                .description("미해소 대사 이슈 수")
                .register(registry);
        this.difference = MultiGauge.builder("settlement.issue.difference")
                .description("OPEN 이슈의 차이 금액 절댓값의 합(원)")
                .register(registry);
        this.resolutionAvg = MultiGauge.builder("settlement.issue.resolution.avg")
                .description("최근 30일에 끝난 이슈의 평균 처리시간")
                .baseUnit("seconds")
                .register(registry);
        this.resolutionCount = MultiGauge.builder("settlement.issue.resolution.count")
                .description("평균 처리시간에 든 이슈 수")
                .register(registry);
        this.scheduleDays = MultiGauge.builder("settlement.schedule.days")
                .description("상태별 영업일 수")
                .register(registry);
        this.expiredRecent = MultiGauge.builder("settlement.schedule.expired.recent")
                .description("최근 3일 안에 만료된 영업일 수")
                .register(registry);
        this.openAge = MultiGauge.builder("settlement.schedule.open.age.max")
                .description("가장 오래된 OPEN 영업일이 끝난 뒤 지난 시간")
                .baseUnit("seconds")
                .register(registry);
        this.missingDays = MultiGauge.builder("settlement.schedule.missing.days")
                .description("행이 열렸어야 하는데 없는 영업일 수")
                .register(registry);
        this.preparedAge = MultiGauge.builder("settlement.close.prepared.age")
                .description("PREPARED로 남은 회차가 준비된 뒤 지난 시간")
                .baseUnit("seconds")
                .register(registry);
        this.reconcileLatest = MultiGauge.builder("settlement.reconcile.latest")
                .description("가장 최근 대사의 상태")
                .register(registry);
        this.reconcileLastSuccess = MultiGauge.builder("settlement.reconcile.last.success")
                .description("마지막으로 성공한 대사가 시작한 시각(epoch 초)")
                .baseUnit("seconds")
                .register(registry);
    }

    @Override
    public String name() {
        return "settlement";
    }

    @Override
    public Cadence cadence() {
        return Cadence.SLOW;
    }

    @Override
    public void refresh(Instant now) {
        List<MultiGauge.Row<?>> issueRows = new ArrayList<>();
        List<MultiGauge.Row<?>> differenceRows = new ArrayList<>();
        queryIssues(issueRows, differenceRows);
        List<MultiGauge.Row<?>> avgRows = new ArrayList<>();
        List<MultiGauge.Row<?>> countRows = new ArrayList<>();
        queryResolutions(now, avgRows, countRows);

        Map<ScheduleDayStatus, Long> dayCounts = new HashMap<>();
        List<LocalDate> oldestOpen = new ArrayList<>();
        jdbc.template().query("""
                SELECT status, COUNT(*), MIN(business_date) FROM settlement_schedule_day
                WHERE status IN ('OPEN', 'EXPIRED') GROUP BY status""", rs -> {
            ScheduleDayStatus status = ScheduleDayStatus.valueOf(rs.getString(1));
            dayCounts.put(status, rs.getLong(2));
            if (status == ScheduleDayStatus.OPEN) {
                oldestOpen.add(rs.getObject(3, LocalDate.class));
            }
        });
        long recentlyExpired = jdbc.template().queryForObject("""
                SELECT COUNT(*) FROM settlement_schedule_day WHERE status = 'EXPIRED' AND finished_at >= ?""",
                Long.class, SnapshotJdbc.utc(now.minus(EXPIRED_RECENT_WINDOW)));
        long missing = missingDayCount(now);
        LocalDateTime preparedAt = jdbc.template().queryForObject(
                "SELECT MIN(prepared_at) FROM settlement_run WHERE status = 'PREPARED'", LocalDateTime.class);
        List<String> latest = jdbc.template().queryForList("""
                SELECT status FROM settlement_job_run WHERE job_type = 'RECONCILE' ORDER BY id DESC LIMIT 1""",
                String.class);
        List<LocalDateTime> lastSuccess = jdbc.template().queryForList("""
                SELECT started_at FROM settlement_job_run WHERE job_type = 'RECONCILE' AND status = 'SUCCEEDED'
                ORDER BY id DESC LIMIT 1""", LocalDateTime.class);

        issues.register(issueRows, true);
        difference.register(differenceRows, true);
        resolutionAvg.register(avgRows, true);
        resolutionCount.register(countRows, true);
        scheduleDays.register(List.of(dayRow(dayCounts, ScheduleDayStatus.OPEN),
                dayRow(dayCounts, ScheduleDayStatus.EXPIRED)), true);
        set(expiredRecent, recentlyExpired);
        set(openAge, oldestOpen.isEmpty() ? 0 : ageSeconds(calendar.endOf(oldestOpen.getFirst()), now));
        set(missingDays, missing);
        set(preparedAge, preparedAt == null ? 0 : ageSeconds(preparedAt.toInstant(ZoneOffset.UTC), now));
        List<MultiGauge.Row<?>> latestRows = new ArrayList<>();
        for (JobRunStatus status : JobRunStatus.values()) {
            latestRows.add(MultiGauge.Row.of(Tags.of("status", status.name()),
                    latest.contains(status.name()) ? 1 : 0));
        }
        reconcileLatest.register(latestRows, true);
        reconcileLastSuccess.register(lastSuccess.stream()
                .<MultiGauge.Row<?>>map(startedAt -> MultiGauge.Row.of(Tags.empty(),
                        startedAt.toInstant(ZoneOffset.UTC).toEpochMilli() / 1000.0))
                .toList(), true);
    }

    private void queryIssues(List<MultiGauge.Row<?>> issueRows, List<MultiGauge.Row<?>> differenceRows) {
        // ABS는 DECIMAL로 바꾼 뒤에 한다(BIGINT 최솟값의 ABS는 오류)
        jdbc.template().query("""
                SELECT issue_type, COALESCE(provider, 'NONE') AS provider, status, COUNT(*) AS cnt,
                       SUM(ABS(CAST(difference AS DECIMAL(20, 0)))) AS diff
                FROM reconciliation_issue WHERE status IN ('WAITING', 'OPEN')
                GROUP BY issue_type, COALESCE(provider, 'NONE'), status""", rs -> {
            String type = rs.getString("issue_type");
            String status = rs.getString("status");
            Tags tags = Tags.of("issue_type", type, "provider", rs.getString("provider"));
            issueRows.add(MultiGauge.Row.of(tags.and("status", status)
                    .and("handling", IssueType.valueOf(type).handling().name()), rs.getLong("cnt")));
            BigDecimal diff = rs.getBigDecimal("diff");
            if (diff != null && IssueStatus.OPEN.name().equals(status)) {
                differenceRows.add(MultiGauge.Row.of(tags, diff));
            }
        });
    }

    private void queryResolutions(Instant now, List<MultiGauge.Row<?>> avgRows,
            List<MultiGauge.Row<?>> countRows) {
        jdbc.template().query("""
                SELECT issue_type, status, COUNT(*) AS cnt,
                       AVG(TIMESTAMPDIFF(MICROSECOND, opened_at, resolved_at)) / 1000000 AS avg_seconds
                FROM reconciliation_issue
                WHERE opened_at IS NOT NULL AND resolved_at >= ? AND status IN ('RESOLVED', 'CLOSED')
                GROUP BY issue_type, status""", rs -> {
            Tags tags = Tags.of("issue_type", rs.getString("issue_type"), "status", rs.getString("status"));
            avgRows.add(MultiGauge.Row.of(tags, rs.getBigDecimal("avg_seconds")));
            countRows.add(MultiGauge.Row.of(tags, rs.getLong("cnt")));
        }, SnapshotJdbc.utc(now.minus(RESOLUTION_WINDOW)));
    }

    /** 일별 체인이 행을 여는 범위에서 행이 없는 영업일 수. 스케줄이 꺼져 있으면 0이다. */
    private long missingDayCount(Instant now) {
        if (!schedule.enabled()) {
            return 0;
        }
        List<LocalDate> due = ScheduleWindow.dueDays(now, calendar, schedule);
        Set<LocalDate> existing = new HashSet<>(jdbc.template().queryForList(
                "SELECT business_date FROM settlement_schedule_day WHERE business_date >= ?", LocalDate.class,
                ScheduleWindow.firstDay(now, calendar, schedule)));
        return due.stream().filter(date -> !existing.contains(date)).count();
    }

    private static MultiGauge.Row<?> dayRow(Map<ScheduleDayStatus, Long> counts, ScheduleDayStatus status) {
        return MultiGauge.Row.of(Tags.of("status", status.name()), counts.getOrDefault(status, 0L));
    }

    private static void set(MultiGauge gauge, Number value) {
        gauge.register(List.of(MultiGauge.Row.of(Tags.empty(), value)), true);
    }

    /** 커밋이 now를 읽은 뒤였거나 인스턴스의 시계가 달라도 음수를 내지 않는다. */
    private static double ageSeconds(Instant since, Instant now) {
        return Math.max(0, Duration.between(since, now).toMillis()) / 1000.0;
    }
}
