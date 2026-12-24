package com.mockpg;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Mock의 영업일. 영업일 D는 mockpg.business-zone 기준 [D 00:00, D+1 00:00)이다. */
@Component
public class MockBusinessDays {

    private final ZoneId zone;

    public MockBusinessDays(@Value("${mockpg.business-zone:Asia/Seoul}") ZoneId zone) {
        this.zone = zone;
    }

    public LocalDate dateOf(Instant instant) {
        return LocalDate.ofInstant(instant, zone);
    }

    public Instant startOf(LocalDate date) {
        return date.atStartOfDay(zone).toInstant();
    }

    /** 영업일의 끝(포함하지 않음) = 다음 날 00:00. */
    public Instant endOf(LocalDate date) {
        return startOf(date.plusDays(1));
    }
}
