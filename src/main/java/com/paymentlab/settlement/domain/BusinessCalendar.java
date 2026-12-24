package com.paymentlab.settlement.domain;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** 영업일 계산. 영업일 D는 정산 시간대의 [D 00:00, D+1 00:00) 구간이다. */
public record BusinessCalendar(ZoneId zone) {

    public LocalDate dateOf(Instant instant) {
        return LocalDate.ofInstant(instant, zone);
    }

    public Instant startOf(LocalDate date) {
        return date.atStartOfDay(zone).toInstant();
    }

    /** 다음 날의 시작. 구간의 끝이며 포함하지 않는다. */
    public Instant endOf(LocalDate date) {
        return startOf(date.plusDays(1));
    }

    public LocalDate today(Clock clock) {
        return dateOf(clock.instant());
    }
}
