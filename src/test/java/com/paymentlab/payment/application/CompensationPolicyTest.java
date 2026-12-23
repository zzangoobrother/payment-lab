package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class CompensationPolicyTest {

    @Test
    void maxAttemptsOutsideOneToThreeFailsStartup() {
        for (int invalid : new int[] {-1, 0, 4}) {
            assertThatThrownBy(() -> new CompensationPolicy(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("payment.compensation.max-attempts: 1 이상 3 이하여야 합니다");
        }
        assertThat(new CompensationPolicy(1).maxAttempts()).isEqualTo(1);
        assertThat(new CompensationPolicy(3).maxAttempts()).isEqualTo(3);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(CompensationPolicy.class)
    static class Binding {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Binding.class);

    @Test
    void bindsDefaultAndAllowedRangeFromProperties() {
        runner.run(context -> assertThat(context.getBean(CompensationPolicy.class).maxAttempts()).isEqualTo(3));
        for (int valid : new int[] {1, 3}) {
            runner.withPropertyValues("payment.compensation.max-attempts=" + valid)
                    .run(context -> assertThat(context.getBean(CompensationPolicy.class).maxAttempts())
                            .isEqualTo(valid));
        }
    }

    @Test
    void outOfRangePropertyFailsContextStartupNamingOnlyThePath() {
        for (int invalid : new int[] {0, 4}) {
            runner.withPropertyValues("payment.compensation.max-attempts=" + invalid)
                    .run(context -> assertThat(context).hasFailed().getFailure()
                            .rootCause()
                            .hasMessage("payment.compensation.max-attempts: 1 이상 3 이하여야 합니다"));
        }
    }

    @Test
    void delaysAreZeroFiveFifteen() {
        CompensationPolicy policy = new CompensationPolicy(3);

        assertThat(policy.delayBefore(1)).isEqualTo(Duration.ZERO);
        assertThat(policy.delayBefore(2)).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.delayBefore(3)).isEqualTo(Duration.ofSeconds(15));
        assertThatThrownBy(() -> policy.delayBefore(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.delayBefore(4)).isInstanceOf(IllegalArgumentException.class);
    }
}
