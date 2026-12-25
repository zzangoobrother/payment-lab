package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 재시도 간격 min(retryMin × 2^(n−1), retryMax)의 경계. */
class RetryIntervalsTest {

    @ParameterizedTest(name = "n={0} min={1} max={2} -> {3}")
    @CsvSource({
            // 첫 시도
            "1, PT1M, PT1H, PT1M",
            "2, PT1M, PT1H, PT2M",
            // 하한과 상한이 같다
            "1, PT5M, PT5M, PT5M",
            "2, PT5M, PT5M, PT5M",
            "100, PT5M, PT5M, PT5M",
            // 상한의 절반에서 두 배는 상한이고, 절반을 1밀리초라도 넘으면 두 배 대신 상한이다
            "2, PT30M, PT1H, PT1H",
            "3, PT30M, PT1H, PT1H",
            "2, PT30M0.001S, PT1H, PT1H",
            "2, PT29M59.999S, PT1H, PT59M59.998S",
            // 두 배가 상한을 막 넘는 n
            "6, PT1M, PT1H, PT32M",
            "7, PT1M, PT1H, PT1H",
            // 아주 큰 횟수에도 넘치지 않는다
            "2147483647, PT1M, PT1H, PT1H",
            "2147483647, PT1S, PT2562047788015215H, PT2562047788015215H"
    })
    void doublesUpToTheCap(int attempts, Duration retryMin, Duration retryMax, Duration expected) {
        assertThat(RetryIntervals.of(attempts, retryMin, retryMax)).isEqualTo(expected);
    }
}
