package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.gateway.routing.ResilienceProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ResilientPaymentGatewayTest {

    private static final AuthorizationRequest REQUEST =
            new AuthorizationRequest("A", "req-1", null, "token", Instant.EPOCH);

    private final FakeGateway delegate = new FakeGateway();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void tearDown() {
        delegate.release.countDown();
        executor.shutdownNow();
    }

    private static ResilienceProperties props(Duration openWait, int bulkheadMax) {
        return new ResilienceProperties(20, 10, 50, openWait, 3, bulkheadMax);
    }

    private ResilientPaymentGateway gateway(ProviderCircuits circuits) {
        return new ResilientPaymentGateway(delegate, circuits);
    }

    private static ProviderCircuits circuits(ResilienceProperties props) {
        return new ProviderCircuits(List.of("A", "B"), props);
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("조건이 5초 안에 충족되지 않았다");
            }
            Thread.sleep(10);
        }
    }

    @Test
    void unknownsOpenTheCircuitAndNextCallIsNotSent() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.result = new GatewayResult.Unknown("timeout");

        for (int i = 0; i < 10; i++) {
            assertThat(gateway.authorize(REQUEST)).isEqualTo(new GatewayResult.Unknown("timeout"));
        }

        assertThat(circuits.isOpen("A")).isTrue();
        assertThat(gateway.authorize(REQUEST)).isEqualTo(new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN));
        assertThat(delegate.authorizeCalls.get()).isEqualTo(10);
    }

    @Test
    void declinesNeverOpenTheCircuit() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.result = new GatewayResult.Declined("LIMIT");

        for (int i = 0; i < 20; i++) {
            gateway.authorize(REQUEST);
        }

        assertThat(circuits.circuitBreaker("A").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(circuits.circuitBreaker("A").getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void connectFailuresCountAsFailures() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.result = new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED);

        for (int i = 0; i < 10; i++) {
            gateway.authorize(REQUEST);
        }

        assertThat(circuits.isOpen("A")).isTrue();
    }

    @Test
    void exceptionsAreRecordedAndRethrown() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.failure = new IllegalStateException("boom");

        for (int i = 0; i < 10; i++) {
            try {
                gateway.authorize(REQUEST);
                throw new AssertionError("예외가 전파돼야 한다");
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessage("boom");
            }
        }

        assertThat(circuits.isOpen("A")).isTrue();
    }

    @Test
    void openTransitionsToHalfOpenWithoutTraffic() throws InterruptedException {
        ProviderCircuits circuits = circuits(props(Duration.ofMillis(200), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.result = new GatewayResult.Unknown("timeout");
        for (int i = 0; i < 10; i++) {
            gateway.authorize(REQUEST);
        }
        circuits.circuitBreaker("B").transitionToForcedOpenState();

        awaitTrue(() -> circuits.circuitBreaker("A").getState() == CircuitBreaker.State.HALF_OPEN);

        // FORCED_OPEN은 자동 전이 대상이 아니다
        Thread.sleep(400);
        assertThat(circuits.circuitBreaker("B").getState()).isEqualTo(CircuitBreaker.State.FORCED_OPEN);
        assertThat(circuits.isOpen("B")).isTrue();
        assertThat(circuits.isOpen("A")).isFalse();
    }

    @Test
    void declinesInHalfOpenCloseTheCircuit() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        circuits.circuitBreaker("A").transitionToOpenState();
        circuits.circuitBreaker("A").transitionToHalfOpenState();
        delegate.result = new GatewayResult.Declined("LIMIT");

        for (int i = 0; i < 3; i++) {
            gateway.authorize(REQUEST);
        }

        assertThat(circuits.circuitBreaker("A").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void halfOpenPermitsExhaustedIsCircuitOpenAndNotRecorded() throws Exception {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        circuits.circuitBreaker("A").transitionToOpenState();
        circuits.circuitBreaker("A").transitionToHalfOpenState();
        delegate.block = true;
        for (int i = 0; i < 3; i++) {
            executor.submit(() -> gateway.authorize(REQUEST));
        }
        awaitTrue(() -> delegate.authorizeCalls.get() == 3);

        GatewayResult fourth = gateway.authorize(REQUEST);

        assertThat(fourth).isEqualTo(new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN));
        assertThat(delegate.authorizeCalls.get()).isEqualTo(3);
        assertThat(circuits.circuitBreaker("A").getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void bulkheadFullReleasesCircuitPermission() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 0));
        ResilientPaymentGateway gateway = gateway(circuits);
        circuits.circuitBreaker("A").transitionToOpenState();
        circuits.circuitBreaker("A").transitionToHalfOpenState();

        for (int i = 0; i < 5; i++) {
            assertThat(gateway.authorize(REQUEST)).isEqualTo(new GatewayResult.NotSent(NotSentReason.BULKHEAD_FULL));
        }

        // 허가가 반납됐다면 HALF_OPEN 허용 3건이 그대로 남아 있다
        CircuitBreaker breaker = circuits.circuitBreaker("A");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(delegate.authorizeCalls.get()).isZero();
    }

    @Test
    void inquiryAndCancelBypassAndAreNotRecorded() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        circuits.circuitBreaker("A").transitionToOpenState();

        assertThat(gateway.inquire(new InquiryRequest("A", "req-1", Instant.EPOCH))).isNull();
        assertThat(gateway.cancel(null)).isNull();
        assertThat(gateway.inquireCancellation(null)).isNull();

        assertThat(delegate.otherCalls.get()).isEqualTo(3);
        assertThat(circuits.circuitBreaker("A").getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(circuits.circuitBreaker("A").getMetrics().getNumberOfNotPermittedCalls()).isZero();
    }

    /** 가짜 delegate. 결과·예외·블로킹을 테스트가 정한다. */
    static class FakeGateway implements PaymentGateway {
        volatile GatewayResult result = new GatewayResult.Approved("ext");
        volatile RuntimeException failure;
        volatile boolean block;
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger authorizeCalls = new AtomicInteger();
        final AtomicInteger otherCalls = new AtomicInteger();

        @Override
        public GatewayResult authorize(AuthorizationRequest request) {
            authorizeCalls.incrementAndGet();
            if (block) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                throw failure;
            }
            return result;
        }

        @Override
        public InquiryResult inquire(InquiryRequest request) {
            otherCalls.incrementAndGet();
            return null;
        }

        @Override
        public CancelResult cancel(CancellationRequest request) {
            otherCalls.incrementAndGet();
            return null;
        }

        @Override
        public CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request) {
            otherCalls.incrementAndGet();
            return null;
        }
    }
}
