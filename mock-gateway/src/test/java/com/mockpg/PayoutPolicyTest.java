package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class PayoutPolicyTest {

    @Test
    void invalidSettingsFailStartup() {
        assertThatIllegalArgumentException().isThrownBy(() -> new PayoutPolicy(-1, new BigDecimal("0.015")));
        assertThatIllegalArgumentException().isThrownBy(() -> new PayoutPolicy(2, new BigDecimal("-0.01")));
        assertThatIllegalArgumentException().isThrownBy(() -> new PayoutPolicy(2, BigDecimal.ONE));
        // 경계값은 허용한다
        PayoutPolicy zero = new PayoutPolicy(0, BigDecimal.ZERO);
        assertThat(zero.expectedDate(LocalDate.parse("2026-12-18"))).isEqualTo("2026-12-18");
        assertThat(zero.feeOf(1_000)).isZero();
    }

    @Test
    void feeOfNonPositiveIsZero() {
        PayoutPolicy policy = new PayoutPolicy(2, new BigDecimal("0.015"));

        assertThat(policy.feeOf(0)).isZero();
        assertThat(policy.feeOf(-1_000_000)).isZero();
        assertThat(policy.feeOf(Long.MIN_VALUE)).isZero();
        assertThat(policy.feeOf(33_333)).isEqualTo(499);
    }
}
