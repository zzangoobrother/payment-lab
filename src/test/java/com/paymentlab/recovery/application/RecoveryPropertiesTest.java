package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 복구 설정 검증. Spring 컨텍스트 없이 생성자를 직접 호출한다. */
class RecoveryPropertiesTest {

    private static RecoveryProperties withMaxApplyFailures(int maxApplyFailures) {
        return new RecoveryProperties(true, Duration.ofSeconds(1), 10, Duration.ofSeconds(30),
                Duration.ofMinutes(30), maxApplyFailures, Duration.ofSeconds(30));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void probeIntervalMustBePositive(int seconds) {
        assertThatThrownBy(() -> new RecoveryProperties(true, Duration.ofSeconds(1), 10, Duration.ofSeconds(30),
                Duration.ofMinutes(30), 3, Duration.ofSeconds(seconds)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("probe-interval");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void maxApplyFailuresBelowOneFailsAtStartup(int value) {
        assertThatThrownBy(() -> withMaxApplyFailures(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-apply-failures");
    }

    @Test
    void maxApplyFailuresOfOneIsAllowed() {
        assertThat(withMaxApplyFailures(1).maxApplyFailures()).isEqualTo(1);
    }
}
