package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ResiliencePropertiesTest {

    @Test
    void bulkheadMaxConcurrentCallsOfZeroIsRejected() {
        assertThatThrownBy(() -> new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payment.gateway.resilience.bulkhead-max-concurrent-calls")
                .hasMessageNotContaining("0 ");
    }

    @Test
    void negativeBulkheadIsRejected() {
        assertThatThrownBy(() -> new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
