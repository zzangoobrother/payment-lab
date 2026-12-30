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
import com.paymentlab.shared.Channel;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ResilientPaymentGatewayTest {

    private static final AuthorizationRequest REQUEST =
            new AuthorizationRequest("A", "req-1", null, "token", Instant.EPOCH, Channel.ONLINE);

    private final FakeGateway delegate = new FakeGateway();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void tearDown() {
        delegate.release.countDown();
        executor.shutdownNow();
    }

    private static ResilienceProperties props(Duration openWait, int bulkheadMax) {
        return new ResilienceProperties(20, 10, 50, openWait, 3, bulkheadMax, 0);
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

        // 같은 OPEN 유지 시간의 A가 전이한 뒤에도 FORCED_OPEN인 B는 그대로다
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
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 1));
        ResilientPaymentGateway gateway = gateway(circuits);
        // 유일한 자리를 미리 차지해 Bulkhead가 가득 찬 상태를 만든다(동시 호출 0은 설정으로 허용되지 않는다)
        assertThat(circuits.bulkhead("A").tryAcquirePermission()).isTrue();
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

    @Test
    void interruptIsNotBulkheadSaturation() throws Exception {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        ResilientPaymentGateway gateway = gateway(circuits);
        CircuitBreaker breaker = circuits.circuitBreaker("A");
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        AtomicReference<Object> outcome = new AtomicReference<>();
        AtomicBoolean interruptedAfter = new AtomicBoolean();

        Thread thread = new Thread(() -> {
            Thread.currentThread().interrupt();
            try {
                outcome.set(gateway.authorize(REQUEST));
            } catch (RuntimeException e) {
                outcome.set(e);
            }
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        thread.join(5000);

        assertThat(outcome.get()).isInstanceOf(RuntimeException.class);
        assertThat(interruptedAfter).isTrue();
        assertThat(delegate.authorizeCalls.get()).isZero();
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isZero();
        // 허가가 반납돼 HALF_OPEN 허용 3건이 그대로 남아 있다
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }

    @Test
    void slowSuccessesAloneNeverOpenTheCircuit() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 20));
        CircuitBreaker breaker = circuits.circuitBreaker("A");

        for (int i = 0; i < 20; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.onSuccess(61, TimeUnit.SECONDS);
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void providersAreIsolated() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 1));
        ResilientPaymentGateway gateway = gateway(circuits);
        circuits.circuitBreaker("A").transitionToOpenState();
        AuthorizationRequest requestB = new AuthorizationRequest("B", "req-b", null, "token", Instant.EPOCH, Channel.ONLINE);

        assertThat(gateway.authorize(REQUEST)).isEqualTo(new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN));
        assertThat(gateway.authorize(requestB)).isInstanceOf(GatewayResult.Approved.class);

        assertThat(circuits.circuitBreaker("B").getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(1);
        assertThat(circuits.circuitBreaker("A").getMetrics().getNumberOfBufferedCalls()).isZero();

        // A의 Bulkhead 자리를 점유해도 B는 영향이 없다
        circuits.circuitBreaker("A").transitionToClosedState();
        assertThat(circuits.bulkhead("A").tryAcquirePermission()).isTrue();
        assertThat(gateway.authorize(REQUEST)).isEqualTo(new GatewayResult.NotSent(NotSentReason.BULKHEAD_FULL));
        assertThat(gateway.authorize(requestB)).isInstanceOf(GatewayResult.Approved.class);
    }

    @Test
    void bulkheadSlotIsReturnedAfterDelegateException() {
        ProviderCircuits circuits = circuits(props(Duration.ofSeconds(30), 1));
        ResilientPaymentGateway gateway = gateway(circuits);
        delegate.failure = new IllegalStateException("boom");

        try {
            gateway.authorize(REQUEST);
            throw new AssertionError("예외가 전파돼야 한다");
        } catch (IllegalStateException expected) {
            // 기대한 예외
        }
        assertThat(circuits.bulkhead("A").getMetrics().getAvailableConcurrentCalls()).isEqualTo(1);

        delegate.failure = null;
        assertThat(gateway.authorize(REQUEST)).isInstanceOf(GatewayResult.Approved.class);
        assertThat(circuits.bulkhead("A").getMetrics().getAvailableConcurrentCalls()).isEqualTo(1);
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
