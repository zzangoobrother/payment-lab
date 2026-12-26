package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.BusinessCalendar;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

/** 따라잡기 범위의 계산(5b 설계 5.7). 일별 체인과 지표가 같은 계산을 쓴다. */
class ScheduleWindowTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final Duration START_DELAY = Duration.ofMinutes(10);

    private final BusinessCalendar calendar = new BusinessCalendar(ZoneId.of("Asia/Seoul"));

    private static SettlementProperties.Schedule schedule(LocalDate startDate) {
        return new SettlementProperties.Schedule(false, startDate, Duration.ofMinutes(1), START_DELAY,
                Duration.ofHours(24), 7, Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofMinutes(10));
    }

    @Test
    void dayIsDueOnlyAfterStartDelay() {
        Instant due = calendar.endOf(DAY).plus(START_DELAY);

        assertThat(ScheduleWindow.dueDays(due.minus(1, ChronoUnit.MICROS), calendar, schedule(DAY))).isEmpty();
        assertThat(ScheduleWindow.dueDays(due, calendar, schedule(DAY))).containsExactly(DAY);
    }

    @Test
    void startsAtStartDateOrLookback() {
        Instant now = calendar.startOf(DAY).plus(Duration.ofHours(12));

        assertThat(ScheduleWindow.firstDay(now, calendar, schedule(DAY.minusDays(2)))).isEqualTo(DAY.minusDays(2));
        assertThat(ScheduleWindow.dueDays(now, calendar, schedule(DAY.minusDays(2))))
                .containsExactly(DAY.minusDays(2), DAY.minusDays(1));
        assertThat(ScheduleWindow.firstDay(now, calendar, schedule(DAY.minusDays(100)))).isEqualTo(DAY.minusDays(7));
        assertThat(ScheduleWindow.dueDays(now, calendar, schedule(DAY.minusDays(100))))
                .hasSize(7).startsWith(DAY.minusDays(7)).endsWith(DAY.minusDays(1));
    }

    @Test
    void withoutStartDateNothingIsDue() {
        Instant now = calendar.startOf(DAY).plus(Duration.ofHours(12));

        assertThat(ScheduleWindow.dueDays(now, calendar, schedule(null))).isEmpty();
        assertThat(ScheduleWindow.firstDay(now, calendar, schedule(null))).isEqualTo(DAY.minusDays(7));
    }
}
