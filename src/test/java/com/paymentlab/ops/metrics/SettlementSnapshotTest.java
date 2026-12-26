package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.TestTime;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 정산 이슈, 스케줄, 대사 상태의 집계(설계 5.7). 행은 SQL로 넣고 묶음은 테스트마다 새 레지스트리로 만든다. */
class SettlementSnapshotTest extends IntegrationTest {

    private static final Instant NOW = TestTime.BASE_TIME;
    /** NOW(2026-12-16T01:00Z)가 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final String ISSUES = "settlement.issues";
    private static final String DIFFERENCE = "settlement.issue.difference";
    private static final String RESOLUTION_AVG = "settlement.issue.resolution.avg";
    private static final String RESOLUTION_COUNT = "settlement.issue.resolution.count";
    private static final String DAYS = "settlement.schedule.days";
    private static final String EXPIRED_RECENT = "settlement.schedule.expired.recent";
    private static final String OPEN_AGE = "settlement.schedule.open.age.max";
    private static final String MISSING_DAYS = "settlement.schedule.missing.days";
    private static final String PREPARED_AGE = "settlement.close.prepared.age";
    private static final String LATEST = "settlement.reconcile.latest";
    private static final String LAST_SUCCESS = "settlement.reconcile.last.success";
    private static final List<String> RUN_STATUSES = List.of("RUNNING", "SUCCEEDED", "FAILED", "ABANDONED");

    @Autowired
    private DataSource dataSource;
    @Autowired
    private BusinessCalendar calendar;
    @Autowired
    private SettlementProperties properties;

    private SimpleMeterRegistry registry;
    private SettlementSnapshot snapshot;
    private int issueSequence;

    @BeforeEach
    void createSnapshot() {
        registry = new SimpleMeterRegistry();
        snapshot = new SettlementSnapshot(new SnapshotJdbc(dataSource), registry, calendar, properties);
    }

    private void issue(String type, String status, String provider, Long difference, Instant openedAt,
            Instant resolvedAt) {
        String ref = "TEST:" + ++issueSequence;
        jdbcTemplate.update("""
                INSERT INTO reconciliation_issue (stage, source_ref, issue_type, status, provider, difference,
                    business_date, first_seen_at, last_seen_at, opened_at, resolved_at, version)
                VALUES ('DEPOSIT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)""",
                ref, type, status, provider, difference, DAY, SnapshotJdbc.utc(NOW), SnapshotJdbc.utc(NOW),
                openedAt == null ? null : SnapshotJdbc.utc(openedAt),
                resolvedAt == null ? null : SnapshotJdbc.utc(resolvedAt));
    }

    private void open(String type, String provider, Long difference) {
        issue(type, "OPEN", provider, difference, NOW, null);
    }

    /** resolvedAt에서 seconds 전에 OPEN이 됐다가 끝난 이슈. */
    private void ended(String status, long seconds, Instant resolvedAt) {
        issue("AMOUNT_MISMATCH", status, "A", null, resolvedAt.minusSeconds(seconds), resolvedAt);
    }

    private void scheduleDay(LocalDate date, String status, Instant finishedAt) {
        jdbcTemplate.update("""
                INSERT INTO settlement_schedule_day (business_date, status, attempts, next_attempt_at, opened_at,
                    finished_at)
                VALUES (?, ?, 0, ?, ?, ?)""",
                date, status, SnapshotJdbc.utc(NOW), SnapshotJdbc.utc(NOW),
                finishedAt == null ? null : SnapshotJdbc.utc(finishedAt));
    }

    private void reconcileRun(String status, Instant startedAt) {
        jdbcTemplate.update("""
                INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until, triggered_by,
                    reason, started_at)
                VALUES ('RECONCILE', ?, '*', ?, ?, 'ops', '테스트', ?)""",
                DAY, status, SnapshotJdbc.utc(NOW), SnapshotJdbc.utc(startedAt));
    }

    private double value(String name, String... tags) {
        return MeterProbe.gauge(registry, name, tags).orElseThrow();
    }

    private void assertLatest(String expected) {
        for (String status : RUN_STATUSES) {
            assertThat(value(LATEST, "status", status)).as(status).isEqualTo(status.equals(expected) ? 1 : 0);
        }
    }

    private SettlementSnapshot snapshotWithSchedule(boolean enabled, LocalDate startDate) {
        SettlementProperties.Schedule base = properties.schedule();
        return new SettlementSnapshot(new SnapshotJdbc(dataSource), registry, calendar,
                new SettlementProperties.Schedule(enabled, startDate, base.pollInterval(), base.startDelay(),
                        base.submitWait(), base.lookbackDays(), base.retryMin(), base.retryMax(), base.lease()));
    }

    @Test
    void emptyDatabaseReportsZeros() {
        snapshot.refresh(NOW);

        assertThat(registry.find(ISSUES).gauges()).isEmpty();
        assertThat(value(DAYS, "status", "OPEN")).isZero();
        assertThat(value(DAYS, "status", "EXPIRED")).isZero();
        for (String name : List.of(EXPIRED_RECENT, OPEN_AGE, MISSING_DAYS, PREPARED_AGE)) {
            assertThat(value(name)).as(name).isZero();
        }
    }

    @Test
    void issuesAreGroupedWithProviderOrNone() {
        open("DEPOSIT_SHORT", "A", null);
        open("DEPOSIT_SHORT", "A", null);
        open("UNMATCHED_DEPOSIT", null, null);
        issue("NOT_DEPOSITED", "WAITING", "B", null, null, null);
        issue("NOT_DEPOSITED", "RESOLVED", "B", null, NOW, NOW);

        snapshot.refresh(NOW);

        assertThat(value(ISSUES, "issue_type", "DEPOSIT_SHORT", "status", "OPEN", "provider", "A")).isEqualTo(2);
        assertThat(value(ISSUES, "issue_type", "UNMATCHED_DEPOSIT", "status", "OPEN", "provider", "NONE"))
                .isEqualTo(1);
        assertThat(value(ISSUES, "issue_type", "NOT_DEPOSITED", "status", "WAITING", "provider", "B")).isEqualTo(1);
        assertThat(registry.find(ISSUES).gauges().stream().mapToDouble(Gauge::value).sum()).isEqualTo(4);
        assertThat(registry.find(ISSUES).gauges()).hasSize(3).allSatisfy(gauge -> assertThat(
                gauge.getId().getTag("handling"))
                .isEqualTo(IssueType.valueOf(gauge.getId().getTag("issue_type")).handling().name()));
    }

    @Test
    void differenceSumsAbsoluteOpenAmounts() {
        open("DEPOSIT_SHORT", "A", -300L);
        open("DEPOSIT_SHORT", "A", 200L);
        open("DEPOSIT_SHORT", "A", null);
        issue("DEPOSIT_SHORT", "WAITING", "A", 1_000L, null, null);
        open("NOT_DEPOSITED", "A", null);

        snapshot.refresh(NOW);

        assertThat(value(DIFFERENCE, "issue_type", "DEPOSIT_SHORT", "provider", "A")).isEqualTo(500);
        assertThat(registry.find(DIFFERENCE).gauges()).hasSize(1);
    }

    @Test
    void longMinDifferenceDoesNotFail() {
        open("AMOUNT_MISMATCH", "A", Long.MIN_VALUE);

        snapshot.refresh(NOW);

        assertThat(value(DIFFERENCE, "issue_type", "AMOUNT_MISMATCH", "provider", "A"))
                .isEqualTo(9.223372036854775808E18);
    }

    @Test
    void resolutionAverageSkipsNeverOpened() {
        ended("RESOLVED", 60, NOW);
        ended("RESOLVED", 120, NOW);
        ended("CLOSED", 30, NOW);
        issue("AMOUNT_MISMATCH", "RESOLVED", "A", null, null, NOW);
        ended("RESOLVED", 9_000, NOW.minus(Duration.ofDays(31)));

        snapshot.refresh(NOW);

        assertThat(value(RESOLUTION_AVG, "issue_type", "AMOUNT_MISMATCH", "status", "RESOLVED")).isEqualTo(90);
        assertThat(value(RESOLUTION_COUNT, "issue_type", "AMOUNT_MISMATCH", "status", "RESOLVED")).isEqualTo(2);
        assertThat(value(RESOLUTION_AVG, "issue_type", "AMOUNT_MISMATCH", "status", "CLOSED")).isEqualTo(30);
        assertThat(value(RESOLUTION_COUNT, "issue_type", "AMOUNT_MISMATCH", "status", "CLOSED")).isEqualTo(1);
    }

    @Test
    void disappearedIssueTypeIsRemoved() {
        open("DEPOSIT_SHORT", "A", 100L);
        ended("RESOLVED", 60, NOW);
        snapshot.refresh(NOW);
        assertThat(registry.find(ISSUES).tags("issue_type", "DEPOSIT_SHORT").gauges()).hasSize(1);

        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        snapshot.refresh(NOW);

        for (String name : List.of(ISSUES, DIFFERENCE, RESOLUTION_AVG, RESOLUTION_COUNT)) {
            assertThat(registry.find(name).gauges()).as(name).isEmpty();
        }
    }

    @Test
    void scheduleDaysAndExpiredWindow() {
        LocalDate openDay = DAY.minusDays(2);
        scheduleDay(DAY.minusDays(10), "EXPIRED", NOW.minus(Duration.ofDays(2)));
        scheduleDay(DAY.minusDays(11), "EXPIRED", NOW.minus(Duration.ofDays(4)));
        scheduleDay(openDay, "OPEN", null);
        // 가장 오래된 OPEN을 고르는지 보려고 더 최근의 OPEN을 하나 더 둔다
        scheduleDay(DAY.minusDays(1), "OPEN", null);
        scheduleDay(DAY.minusDays(3), "DONE", NOW);

        snapshot.refresh(NOW);

        assertThat(value(DAYS, "status", "EXPIRED")).isEqualTo(2);
        assertThat(value(DAYS, "status", "OPEN")).isEqualTo(2);
        assertThat(value(EXPIRED_RECENT)).isEqualTo(1);
        assertThat(value(OPEN_AGE)).isEqualTo(Duration.between(calendar.endOf(openDay), NOW).toSeconds());
    }

    @Test
    void missingDaysOnlyWhenEnabled() {
        LocalDate startDate = DAY.minusDays(3);
        scheduleDay(DAY.minusDays(2), "DONE", NOW);

        snapshotWithSchedule(true, startDate).refresh(NOW);

        assertThat(value(MISSING_DAYS)).isEqualTo(2);

        registry = new SimpleMeterRegistry();
        snapshotWithSchedule(false, startDate).refresh(NOW);

        assertThat(value(MISSING_DAYS)).isZero();
    }

    @Test
    void reconcileLatestUsesRunIdNotTime() {
        Instant started = NOW.minusSeconds(120);
        reconcileRun("SUCCEEDED", started);
        reconcileRun("FAILED", started);

        snapshot.refresh(NOW);

        assertLatest("FAILED");
        assertThat(value(LAST_SUCCESS)).isEqualTo(started.getEpochSecond());

        // 인스턴스의 시계가 어긋나면 ID가 큰 실행의 시작 시각이 더 이를 수 있다
        reconcileRun("RUNNING", started.minusSeconds(60));
        snapshot.refresh(NOW);

        assertLatest("RUNNING");

        // 마지막 성공도 시작 시각이 아니라 ID가 가장 큰 성공이다
        reconcileRun("SUCCEEDED", started.minusSeconds(30));
        snapshot.refresh(NOW);

        assertThat(value(LAST_SUCCESS)).isEqualTo(started.minusSeconds(30).getEpochSecond());
    }

    @Test
    void noReconcileYet() {
        snapshot.refresh(NOW);

        assertLatest(null);
        assertThat(registry.find(LAST_SUCCESS).gauges()).isEmpty();
    }
}
