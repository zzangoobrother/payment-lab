package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.JobType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 체인 테스트의 공통 검사(4d 설계 6장). 주기가 지급 예정 내려받기를 부르려는 그 순간에, 닫으면 안 되는 영업일을
 * 닫게 되는지 본다. 판정 코드(DayPlanner, ChainFactsReader)를 쓰지 않고 SQL로 직접 읽는다. 시각이 아니라 그
 * 순간의 상태를 보므로 테스트 시계가 멈춰 있어도 성립한다.
 */
public final class PrematurePayoutWatch {

    private final JdbcTemplate jdbc;
    private final BusinessCalendar calendar;
    private final Clock clock;
    private final LocalDate startDate;
    private final Duration submitWait;
    private final List<String> violations = new CopyOnWriteArrayList<>();

    public PrematurePayoutWatch(JdbcTemplate jdbc, BusinessCalendar calendar, Clock clock, LocalDate startDate,
            Duration submitWait) {
        this.jdbc = jdbc;
        this.calendar = calendar;
        this.clock = clock;
        this.startDate = startDate;
        this.submitWait = submitWait;
    }

    /** hooks.beforeChainStep의 인자를 그대로 넘긴다. */
    public void observe(LocalDate businessDate, String provider, JobType type) {
        if (type != JobType.IMPORT_PAYOUTS || closed(provider, businessDate)) {
            return;
        }
        if (!submitFinished(provider, businessDate) && !deadlinePassed(businessDate)) {
            violations.add(provider + " " + businessDate + ": 그날의 청구가 끝나기 전에 닫는다");
        }
        for (LocalDate date = startDate; date.isBefore(businessDate); date = date.plusDays(1)) {
            if (!deadlinePassed(date) && !submitFinished(provider, date) && !closed(provider, date)) {
                violations.add(provider + " " + businessDate + ": 청구를 기다리는 " + date + "까지 닫는다");
            }
        }
    }

    public void assertNoViolation() {
        assertThat(violations).as("청구가 끝나기 전의 지급 예정 내려받기").isEmpty();
    }

    private boolean closed(String provider, LocalDate businessDate) {
        return count("SELECT COUNT(*) FROM import_file WHERE source_type = 'PAYOUTS' AND source = ?"
                + " AND business_date >= ? AND downloaded_at IS NOT NULL", provider, businessDate) > 0;
    }

    private boolean submitFinished(String provider, LocalDate businessDate) {
        boolean succeeded = count("SELECT COUNT(*) FROM settlement_job_run WHERE job_type = 'SUBMIT_ACQUISITION'"
                + " AND status = 'SUCCEEDED' AND scope = ? AND business_date = ?", provider, businessDate) > 0;
        long unconfirmed = count("""
                SELECT COUNT(*) FROM payment_entry e
                JOIN payment_attempt a ON a.id = e.attempt_id
                LEFT JOIN acquisition_request r ON r.payment_entry_id = e.id
                WHERE a.provider = ? AND e.created_at >= ? AND e.created_at < ?
                  AND (r.id IS NULL OR r.status IN ('CREATED', 'UNKNOWN'))""",
                provider, utc(calendar.startOf(businessDate)), utc(calendar.endOf(businessDate)));
        return succeeded && unconfirmed == 0;
    }

    private boolean deadlinePassed(LocalDate businessDate) {
        return !clock.instant().isBefore(calendar.endOf(businessDate).plus(submitWait));
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
