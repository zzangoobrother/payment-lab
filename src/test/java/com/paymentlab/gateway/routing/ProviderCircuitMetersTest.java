package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.MeterProbe;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 회로·Bulkhead 지표(설계 5.5). */
@ExtendWith(OutputCaptureExtension.class)
class ProviderCircuitMetersTest {

    private static final String STATE = "payment.gateway.circuit.state";
    private static final String TRANSITIONS = "payment.gateway.circuit.transitions";
    private static final String BULKHEAD = "payment.gateway.bulkhead.available";
    private static final String ONLINE_BULKHEAD = "payment.gateway.bulkhead.online.available";
    private static final int MINIMUM_CALLS = 4;

    private final ProviderCircuits circuits = new ProviderCircuits(List.of("A", "B"),
            new ResilienceProperties(MINIMUM_CALLS, MINIMUM_CALLS, 50, Duration.ofSeconds(30), 3, 5, 0));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private void fail(String provider) {
        CircuitBreaker circuitBreaker = circuits.circuitBreaker(provider);
        for (int i = 0; i < MINIMUM_CALLS; i++) {
            circuitBreaker.onError(1, TimeUnit.MILLISECONDS, new IllegalStateException("실패"));
        }
    }

    private void assertOnlyState(String provider, CircuitBreaker.State expected) {
        for (CircuitBreaker.State state : CircuitBreaker.State.values()) {
            assertThat(MeterProbe.gauge(registry, STATE, "provider", provider, "state", state.name()))
                    .as("%s %s", provider, state)
                    .hasValue(state == expected ? 1 : 0);
        }
    }

    @Test
    void stateGaugeHasSingleOne() {
        new ProviderCircuitMeters(circuits).bindTo(registry);
        assertOnlyState("A", CircuitBreaker.State.CLOSED);
        assertOnlyState("B", CircuitBreaker.State.CLOSED);

        fail("A");

        assertOnlyState("A", CircuitBreaker.State.OPEN);
        assertOnlyState("B", CircuitBreaker.State.CLOSED);
    }

    @Test
    void transitionsStartAtZero() {
        new ProviderCircuitMeters(circuits).bindTo(registry);
        for (String provider : circuits.providers()) {
            for (CircuitBreaker.State state : CircuitBreaker.State.values()) {
                assertThat(registry.find(TRANSITIONS).tags("provider", provider, "to", state.name()).counter())
                        .as("%s %s", provider, state)
                        .isNotNull()
                        .extracting(Counter::count).isEqualTo(0.0);
            }
        }

        fail("A");
        assertThat(MeterProbe.count(registry, TRANSITIONS, "provider", "A", "to", "OPEN")).isEqualTo(1);

        // 열린 회로에 온 요청은 허가를 못 받을 뿐 전이가 아니다
        for (int i = 0; i < 3; i++) {
            assertThat(circuits.circuitBreaker("A").tryAcquirePermission()).isFalse();
        }
        assertThat(MeterProbe.count(registry, TRANSITIONS, "provider", "A")).isEqualTo(1);
        assertThat(MeterProbe.count(registry, TRANSITIONS, "provider", "B")).isZero();
    }

    @Test
    void bulkheadGaugeFollowsPermits() {
        new ProviderCircuitMeters(circuits).bindTo(registry);
        Bulkhead bulkhead = circuits.bulkhead("A");
        assertThat(MeterProbe.gauge(registry, BULKHEAD, "provider", "A")).hasValue(5);

        assertThat(bulkhead.tryAcquirePermission()).isTrue();
        assertThat(MeterProbe.gauge(registry, BULKHEAD, "provider", "A")).hasValue(4);

        bulkhead.onComplete();
        assertThat(MeterProbe.gauge(registry, BULKHEAD, "provider", "A")).hasValue(5);
    }

    private static ProviderCircuits fiveSlots(int posReserved) {
        return new ProviderCircuits(List.of("A"),
                new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, 5, posReserved));
    }

    @Test
    void onlineGaugeFollowsTheOnlineLimit() {
        ProviderCircuits reserved = fiveSlots(2);
        new ProviderCircuitMeters(reserved).bindTo(registry);
        assertThat(MeterProbe.gauge(registry, ONLINE_BULKHEAD, "provider", "A")).hasValue(3);
        Bulkhead online = reserved.onlineLimit("A").orElseThrow();

        assertThat(online.tryAcquirePermission()).isTrue();
        assertThat(MeterProbe.gauge(registry, ONLINE_BULKHEAD, "provider", "A")).hasValue(2);

        online.onComplete();
        assertThat(MeterProbe.gauge(registry, ONLINE_BULKHEAD, "provider", "A")).hasValue(3);
    }

    @Test
    void onlineGaugeEqualsTheTotalWithoutReservation() {
        ProviderCircuits unreserved = fiveSlots(0);
        new ProviderCircuitMeters(unreserved).bindTo(registry);

        assertThat(unreserved.bulkhead("A").tryAcquirePermission()).isTrue();

        assertThat(MeterProbe.gauge(registry, BULKHEAD, "provider", "A")).hasValue(4);
        assertThat(MeterProbe.gauge(registry, ONLINE_BULKHEAD, "provider", "A")).hasValue(4);
    }

    @Test
    void failingCounterLogsOnlyExceptionClass(CapturedOutput output) {
        SimpleMeterRegistry broken = new SimpleMeterRegistry() {
            @Override
            protected Counter newCounter(Meter.Id id) {
                return new Counter() {
                    @Override
                    public void increment(double amount) {
                        throw new IllegalStateException("지표 저장소 장애");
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
        };
        new ProviderCircuitMeters(circuits).bindTo(broken);

        circuits.circuitBreaker("A").transitionToOpenState();

        // 리스너의 예외는 resilience4j도 잡아 주지만 그때는 메시지와 스택이 로그에 남는다
        assertThat(output).contains("exception=java.lang.IllegalStateException").doesNotContain("지표 저장소 장애");
    }
}
