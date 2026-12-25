package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** 수수료 계산식(설계 5.5): 순매입액 × 요율을 그룹마다 한 번 원 단위로 버린다. */
class FeePolicyTest {

    private static final BigDecimal RATE = new BigDecimal("0.015000");

    @Test
    void pdfExampleFeeIs3150() {
        assertThat(FeePolicy.feeOf(210_000, RATE)).isEqualTo(3_150);
    }

    @Test
    void feeIsFlooredOnce() {
        // F-1: 33,333 × 0.015 = 499.995
        assertThat(FeePolicy.feeOf(33_333, RATE)).isEqualTo(499);
    }

    @Test
    void nonPositiveNetHasZeroFee() {
        assertThat(FeePolicy.feeOf(0, RATE)).isZero();
        assertThat(FeePolicy.feeOf(-30_000, RATE)).isZero();
    }

    @Test
    void largeNetDoesNotLosePrecision() {
        long expected = BigInteger.valueOf(Long.MAX_VALUE)
                .multiply(BigInteger.valueOf(999_999))
                .divide(BigInteger.valueOf(1_000_000))
                .longValueExact();

        assertThat(FeePolicy.feeOf(Long.MAX_VALUE, new BigDecimal("0.999999"))).isEqualTo(expected);
    }
}
