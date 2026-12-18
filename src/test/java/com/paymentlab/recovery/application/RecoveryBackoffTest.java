package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RecoveryBackoffTest {

    private static RecoveryJitter fixed(double factor) {
        return new RecoveryJitter() {
            @Override
            public double factor() {
                return factor;
            }
        };
    }

    @Test
    void delaysFollowFiveFifteenSixtyThreeHundredSecondsCapped() {
        RecoveryBackoff backoff = new RecoveryBackoff(fixed(1.0));

        assertThat(backoff.nextDelay(0)).isEqualTo(Duration.ofSeconds(5));
        assertThat(backoff.nextDelay(1)).isEqualTo(Duration.ofSeconds(15));
        assertThat(backoff.nextDelay(2)).isEqualTo(Duration.ofSeconds(60));
        assertThat(backoff.nextDelay(3)).isEqualTo(Duration.ofSeconds(300));
        assertThat(backoff.nextDelay(4)).isEqualTo(Duration.ofSeconds(300));
        assertThat(backoff.nextDelay(5)).isEqualTo(Duration.ofSeconds(300));
        assertThat(backoff.nextDelay(1_000)).isEqualTo(Duration.ofSeconds(300));
    }

    @Test
    void jitterStaysWithinTwentyPercent() {
        assertThat(new RecoveryBackoff(fixed(0.8)).nextDelay(1)).isEqualTo(Duration.ofSeconds(12));
        assertThat(new RecoveryBackoff(fixed(1.2)).nextDelay(1)).isEqualTo(Duration.ofSeconds(18));
        assertThat(new RecoveryBackoff(fixed(0.8)).nextDelay(3)).isEqualTo(Duration.ofSeconds(240));
        assertThat(new RecoveryBackoff(fixed(1.2)).nextDelay(3)).isEqualTo(Duration.ofSeconds(360));

        // 기본 jitter 구현도 0.8~1.2 범위를 벗어나지 않는다
        RecoveryJitter real = new RecoveryJitter();
        for (int i = 0; i < 10_000; i++) {
            assertThat(real.factor()).isBetween(0.8, 1.2);
        }
    }
}
