package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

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
