package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ResiliencePropertiesTest {

    private static final String POS_RESERVED = "payment.gateway.resilience.pos-reserved-concurrent-calls";

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ResilienceProperties.class)
    static class PropertiesOnly {
    }

    private static ResilienceProperties reserved(int posReserved) {
        return new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, 20, posReserved);
    }

    @Test
    void bulkheadMaxConcurrentCallsOfZeroIsRejected() {
        assertThatThrownBy(() -> new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payment.gateway.resilience.bulkhead-max-concurrent-calls")
                .hasMessageNotContaining("0 ");
    }

    @Test
    void negativeBulkheadIsRejected() {
        assertThatThrownBy(() -> new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, -1, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void posReservedOutOfRangeIsRejected() {
        for (int invalid : new int[] {-1, 20, 21}) {
            assertThatThrownBy(() -> reserved(invalid))
                    .as("매장 몫 %d", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(POS_RESERVED);
        }
        for (int valid : new int[] {0, 19}) {
            assertThatCode(() -> reserved(valid)).as("매장 몫 %d", valid).doesNotThrowAnyException();
        }
    }

    @Test
    void misconfiguredReservationFailsStartup() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(PropertiesOnly.class);

        for (int invalid : new int[] {-1, 20, 21}) {
            runner.withPropertyValues(POS_RESERVED + "=" + invalid).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).hasStackTraceContaining(POS_RESERVED);
            });
        }
        runner.withPropertyValues(POS_RESERVED + "=4").run(context -> assertThat(
                context.getBean(ResilienceProperties.class).posReservedConcurrentCalls()).isEqualTo(4));
        runner.run(context -> assertThat(
                context.getBean(ResilienceProperties.class).posReservedConcurrentCalls()).isZero());
    }
}
