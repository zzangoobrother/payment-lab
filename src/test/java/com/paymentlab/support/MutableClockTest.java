package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class MutableClockTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Test
    void withZoneReturnsDerivedClockSharingInstant() {
        MutableClock clock = new MutableClock(TestTime.BASE_TIME);

        Clock seoul = clock.withZone(SEOUL);

        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(seoul.getZone()).isEqualTo(SEOUL);
        clock.set(TestTime.BASE_TIME.plusSeconds(10));
        assertThat(seoul.instant()).isEqualTo(clock.instant());
        clock.advance(Duration.ofMinutes(1));
        assertThat(seoul.instant()).isEqualTo(TestTime.BASE_TIME.plusSeconds(70)).isEqualTo(clock.instant());
    }

    @Test
    void withSameZoneReturnsSelf() {
        MutableClock clock = new MutableClock(Instant.EPOCH);

        assertThat(clock.withZone(ZoneOffset.UTC)).isSameAs(clock);
    }
}
