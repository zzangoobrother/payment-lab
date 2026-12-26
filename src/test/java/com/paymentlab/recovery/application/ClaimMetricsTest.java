package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 선점 실패 지표(설계 5.7). 레지스트리는 컨텍스트가 공유하므로 누계는 증가분으로 단언한다.
 * 연속 실패는 게이지 값 그대로 본다.
 */
class ClaimMetricsTest extends RecoveryScenarios {

    private static final String FAILURES = "payment.recovery.claim.failures";
    private static final String CONSECUTIVE = "payment.recovery.claim.consecutive.failures";
    private static final String OWNER = "claim-metrics-worker";

    @Autowired
    private RecoveryWorker worker;
    @Autowired
    private MeterRegistry registry;

    private double failures() {
        return MeterProbe.count(registry, FAILURES);
    }

    private double consecutive() {
        return MeterProbe.gauge(registry, CONSECUTIVE).orElseThrow();
    }

    private void failClaim() {
        doThrow(new IllegalStateException("선점 실패")).when(claimer).claimNext(anyString(), anySet());
    }

    private void succeedClaim() {
        doCallRealMethod().when(claimer).claimNext(anyString(), anySet());
    }

    @Test
    void consecutiveFailuresGrowAndReset() {
        worker.runOnce(OWNER);
        double before = failures();

        failClaim();
        worker.runOnce(OWNER);
        worker.runOnce(OWNER);

        assertThat(failures() - before).isEqualTo(2);
        assertThat(consecutive()).isEqualTo(2);

        succeedClaim();
        assertThat(worker.runOnce(OWNER)).isZero();

        assertThat(consecutive()).isZero();
        assertThat(failures() - before).isEqualTo(2);
    }

    @Test
    void successBetweenFailuresResets() {
        worker.runOnce(OWNER);
        double before = failures();

        failClaim();
        worker.runOnce(OWNER);
        prepareSending("O-CLAIM-RESET", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        stubInquiry(new InquiryResult.Pending());
        // 실제 선점 성공 직후의 선점이 실패한다. 빈 결과가 끼지 않아, 성공만으로 연속 실패가 풀려야 한다
        doCallRealMethod().doThrow(new IllegalStateException("선점 실패"))
                .when(claimer).claimNext(anyString(), anySet());

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(failures() - before).isEqualTo(2);
        assertThat(consecutive()).isEqualTo(1);
    }

    @Test
    void workerBehaviorIsUnchanged() {
        prepareSending("O-CLAIM", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        stubInquiry(new InquiryResult.Pending());
        // 첫 선점은 실제로 하고 두 번째 선점에서 실패한다
        doCallRealMethod().doThrow(new IllegalStateException("선점 실패"))
                .when(claimer).claimNext(anyString(), anySet());
        double before = failures();

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(failures() - before).isEqualTo(1);
        assertThat(consecutive()).isEqualTo(1);
    }

    @Test
    void recordingFailureDoesNotEscape() {
        ClaimMetrics metrics = new ClaimMetrics(new BrokenCounterRegistry());

        assertThatCode(metrics::failed).doesNotThrowAnyException();
        assertThatCode(metrics::succeeded).doesNotThrowAnyException();
    }

    /** 카운터를 올릴 때마다 예외를 던지는 레지스트리. */
    private static final class BrokenCounterRegistry extends SimpleMeterRegistry {

        @Override
        protected Counter newCounter(Meter.Id id) {
            return new Counter() {
                @Override
                public void increment(double amount) {
                    throw new IllegalStateException("지표 고장");
                }

                @Override
                public double count() {
                    return 0;
                }

                @Override
                public Meter.Id getId() {
                    return id;
                }
            };
        }
    }
}
