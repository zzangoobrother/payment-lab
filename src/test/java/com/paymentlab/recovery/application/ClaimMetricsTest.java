package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.function.ToDoubleFunction;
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
    @Autowired
    private List<RecoveryHandler<?>> handlers;
    @Autowired
    private RecoveryProperties properties;

    private double failures() {
        return MeterProbe.count(registry, FAILURES, "provider", "ALL");
    }

    private double consecutive() {
        return consecutive("ALL");
    }

    private double consecutive(String provider) {
        return MeterProbe.gauge(registry, CONSECUTIVE, "provider", provider).orElseThrow();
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
    void probeClaimFailuresAccumulate() {
        ProviderHealth health = new ProviderHealth(Duration.ofSeconds(30));
        // 앞 테스트가 남긴 값에서 시작하지 않게 한다
        worker.runOnce(OWNER, "A", new ProviderHealth(Duration.ofSeconds(30)));
        doThrow(new IllegalStateException("정찰 선점 실패")).when(claimer).claimProbe(anyString(), anyString());

        for (int expected = 1; expected <= 3; expected++) {
            assertThat(worker.runOnce(OWNER, "A", health))
                    .isEqualTo(new RecoveryWorker.RunReport(0, true));
            assertThat(consecutive("A")).isEqualTo(expected);
        }

        doCallRealMethod().when(claimer).claimProbe(anyString(), anyString());
        assertThat(worker.runOnce(OWNER, "A", health)).isEqualTo(new RecoveryWorker.RunReport(0, false));
        assertThat(consecutive("A")).isZero();
    }

    @Test
    void providersAreCountedApart() {
        ProviderHealth health = new ProviderHealth(Duration.ofSeconds(30));
        worker.runOnce(OWNER, "A", new ProviderHealth(Duration.ofSeconds(30)));
        double before = MeterProbe.count(registry, FAILURES, "provider", "A");
        doThrow(new IllegalStateException("선점 실패")).when(claimer).claimNext(anyString(), eq("A"), anySet());

        worker.runOnce(OWNER, "A", health);
        worker.runOnce(OWNER, "A", health);
        worker.runOnce(OWNER, "B", new ProviderHealth(Duration.ofSeconds(30)));

        assertThat(consecutive("A")).isEqualTo(2);
        assertThat(consecutive("B")).isZero();
        assertThat(MeterProbe.count(registry, FAILURES, "provider", "A") - before).isEqualTo(2);
    }

    @Test
    void configuredProvidersAreExposedAsZeroBeforeAnyRun() {
        MeterRegistry fresh = new SimpleMeterRegistry();

        new ClaimMetrics(fresh, providerCircuits);

        for (String provider : new String[] {"A", "B"}) {
            assertThat(MeterProbe.gauge(fresh, CONSECUTIVE, "provider", provider)).hasValue(0);
            assertThat(fresh.find(FAILURES).tag("provider", provider).counter()).isNotNull()
                    .extracting(Counter::count).isEqualTo(0.0);
        }
    }

    @Test
    void providerIgnoringSeriesIsNotExposedBeforeItIsUsed() {
        MeterRegistry fresh = new SimpleMeterRegistry();

        new ClaimMetrics(fresh, providerCircuits);

        assertThat(fresh.find(FAILURES).tag("provider", "ALL").counter()).isNull();
        assertThat(fresh.find(CONSECUTIVE).tag("provider", "ALL").gauge()).isNull();
    }

    @Test
    void brokenRegistrationDoesNotAbandonClaimedTask() {
        LateBrokenRegistry broken = new LateBrokenRegistry();
        ClaimMetrics metrics = new ClaimMetrics(broken, providerCircuits);
        RecoveryWorker brokenWorker = new RecoveryWorker(claimer, handlers, properties, failureRecorder, metrics,
                testTime.clock());
        Sending s = prepareSending("O-CLAIM-BROKEN", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        stubInquiry(new InquiryResult.Pending());
        broken.broken = true;

        assertThat(brokenWorker.runOnce(OWNER)).isEqualTo(1);

        assertThat(taskRow(s.attemptId()).get("lease_owner")).isNull();
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("PENDING");
        assertThatCode(() -> metrics.succeeded("UNKNOWN")).doesNotThrowAnyException();
        assertThatCode(() -> metrics.failed("UNKNOWN")).doesNotThrowAnyException();
    }

    @Test
    void recordingFailureDoesNotEscape() {
        ClaimMetrics metrics = new ClaimMetrics(new BrokenCounterRegistry(), providerCircuits);

        assertThatCode(() -> metrics.failed("ALL")).doesNotThrowAnyException();
        assertThatCode(() -> metrics.succeeded("ALL")).doesNotThrowAnyException();
    }

    /** 고장을 켠 뒤에는 새 지표를 등록할 수 없는 레지스트리. */
    private static final class LateBrokenRegistry extends SimpleMeterRegistry {

        private boolean broken;

        @Override
        protected Counter newCounter(Meter.Id id) {
            if (broken) {
                throw new IllegalStateException("지표 등록 고장");
            }
            return super.newCounter(id);
        }

        @Override
        protected <T> Gauge newGauge(Meter.Id id, T obj, ToDoubleFunction<T> valueFunction) {
            if (broken) {
                throw new IllegalStateException("지표 등록 고장");
            }
            return super.newGauge(id, obj, valueFunction);
        }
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
