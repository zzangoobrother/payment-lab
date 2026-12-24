package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class BusinessCalendarTest {

    private final BusinessCalendar calendar = new BusinessCalendar(ZoneId.of("Asia/Seoul"));

    @Test
    void boundaryInstantsFallOnExpectedDays() {
        LocalDate day23 = LocalDate.parse("2026-12-23");
        LocalDate day24 = LocalDate.parse("2026-12-24");

        assertThat(calendar.dateOf(Instant.parse("2026-12-23T14:59:59.999999Z"))).isEqualTo(day23);
        assertThat(calendar.dateOf(Instant.parse("2026-12-23T15:00:00Z"))).isEqualTo(day24);
        assertThat(calendar.startOf(day24)).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
        // 구간의 끝은 다음 날의 시작이며 그 시각은 포함하지 않는다
        assertThat(calendar.endOf(day23)).isEqualTo(calendar.startOf(day24));
    }

    @Test
    void todayFollowsClockInBusinessZone() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-23T15:00:00Z"), ZoneOffset.UTC);

        assertThat(calendar.today(clock)).isEqualTo(LocalDate.parse("2026-12-24"));
    }
}
