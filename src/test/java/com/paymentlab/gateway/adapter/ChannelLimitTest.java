package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.gateway.adapter.ResilientPaymentGatewayTest.FakeGateway;
import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.gateway.routing.ResilienceProperties;
import com.paymentlab.shared.Channel;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 매장 몫을 남기는 온라인 승인 상한(Phase 6a 설계 5장). 전체 20, 매장 몫 4다. */
class ChannelLimitTest {

    private static final GatewayResult FULL = new GatewayResult.NotSent(NotSentReason.BULKHEAD_FULL);

    private final FakeGateway delegate = new FakeGateway();
    private final ProviderCircuits circuits = circuits(20, 4);
    private final ResilientPaymentGateway gateway = new ResilientPaymentGateway(delegate, circuits);
    private final AuthorizationRequest online = request(Channel.ONLINE);
    private final AuthorizationRequest pos = request(Channel.POS);

    private static ProviderCircuits circuits(int total, int posReserved) {
        return new ProviderCircuits(List.of("A", "B"),
                new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, total, posReserved));
    }

    private static AuthorizationRequest request(Channel channel) {
        return new AuthorizationRequest("A", "req-1", null, "token", Instant.EPOCH, channel);
    }

    private Bulkhead onlineLimit() {
        return circuits.onlineLimit("A").orElseThrow();
    }

    private Bulkhead total() {
        return circuits.bulkhead("A");
    }

    private int availableOnline() {
        return onlineLimit().getMetrics().getAvailableConcurrentCalls();
    }

    private int availableTotal() {
        return total().getMetrics().getAvailableConcurrentCalls();
    }

    /** 진행 중인 온라인 승인처럼 상한과 전체 한도를 함께 쥔다. */
    private void occupyOnline(int count) {
        for (int i = 0; i < count; i++) {
            assertThat(onlineLimit().tryAcquirePermission()).isTrue();
            assertThat(total().tryAcquirePermission()).isTrue();
        }
    }

    private List<Runnable> occupyTotal(int count) {
        Bulkhead total = total();
        List<Runnable> releases = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            assertThat(total.tryAcquirePermission()).isTrue();
            releases.add(total::onComplete);
        }
        return releases;
    }

    /** 두 Bulkhead의 permitted·rejected·finished를 일어난 순서로 적는다. */
    private List<String> recordEvents() {
        List<String> events = new CopyOnWriteArrayList<>();
        record(events, "online", onlineLimit());
        record(events, "total", total());
        return events;
    }

    private static void record(List<String> events, String name, Bulkhead bulkhead) {
        bulkhead.getEventPublisher()
                .onCallPermitted(event -> events.add(name + "-permitted"))
                .onCallRejected(event -> events.add(name + "-rejected"))
                .onCallFinished(event -> events.add(name + "-finished"));
    }

    private static CircuitBreaker halfOpen(ProviderCircuits circuits) {
        CircuitBreaker breaker = circuits.circuitBreaker("A");
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        return breaker;
    }

    private static void assertHalfOpenPermitsLeft(ProviderCircuits circuits, int expected) {
        CircuitBreaker breaker = circuits.circuitBreaker("A");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        for (int i = 0; i < expected; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
        }
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }

    private record Outcome(Object thrown, boolean interruptedAfter) {
    }

    /** 별도 스레드에서 온라인 승인을 보내 던진 것(또는 결과)과 그 뒤의 인터럽트 플래그를 돌려준다. */
    private Outcome authorizeOnOtherThread(boolean interruptFirst) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        AtomicBoolean interruptedAfter = new AtomicBoolean();
        Thread thread = new Thread(() -> {
            if (interruptFirst) {
                Thread.currentThread().interrupt();
            }
            try {
                outcome.set(gateway.authorize(online));
            } catch (RuntimeException e) {
                outcome.set(e);
            }
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        thread.join(5000);
        assertThat(thread.isAlive()).isFalse();
        return new Outcome(outcome.get(), interruptedAfter.get());
    }

    @Test
    void onlineStopsAtItsLimitAndPosStillGoesOut() {
        occupyOnline(16);

        assertThat(gateway.authorize(online)).isEqualTo(FULL);
        assertThat(gateway.authorize(pos)).isInstanceOf(GatewayResult.Approved.class);
        assertThat(availableTotal()).isEqualTo(4);
    }

    /** 온라인이 전체 자리를 먼저 쥐면 그 순간 매장이 거절된다. 상한에 걸린 온라인은 전체 한도를 건드리지 않아야 한다. */
    @Test
    void rejectedOnlineNeverTouchesTheTotalLimit() {
        occupyOnline(16);
        List<String> events = recordEvents();

        gateway.authorize(online);

        assertThat(events).containsExactly("online-rejected");
    }

    @Test
    void onlineTakesItsLimitFirstAndReturnsTheTotalFirst() {
        List<String> events = recordEvents();

        gateway.authorize(online);

        assertThat(events).containsExactly("online-permitted", "total-permitted", "total-finished", "online-finished");
    }

    @Test
    void posUsesOnlyTheTotalLimit() {
        List<String> events = recordEvents();

        gateway.authorize(pos);

        assertThat(events).containsExactly("total-permitted", "total-finished");
    }

    @Test
    void posMayUseEverySlotAndOnlineLeaksNothingWhileItWaits() {
        List<Runnable> releases = occupyTotal(20);

        assertThat(gateway.authorize(pos)).isEqualTo(FULL);
        for (int i = 0; i < 30; i++) {
            assertThat(gateway.authorize(online)).isEqualTo(FULL);
        }
        assertThat(availableOnline()).isEqualTo(16);

        releases.forEach(Runnable::run);
        assertThat(gateway.authorize(online)).isInstanceOf(GatewayResult.Approved.class);
    }

    @Test
    void permitsComeBackAfterEveryKindOfEnd() {
        List<GatewayResult> results = List.of(new GatewayResult.Approved("ext"), new GatewayResult.Declined("LIMIT"),
                new GatewayResult.Unknown("timeout"), new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
        for (GatewayResult result : results) {
            circuits.resetAll();
            delegate.result = result;
            assertThat(gateway.authorize(online)).isEqualTo(result);
        }
        circuits.resetAll();
        delegate.failure = new IllegalStateException("boom");
        assertThatThrownBy(() -> gateway.authorize(online))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");

        assertThat(delegate.authorizeCalls.get()).isEqualTo(5);
        assertThat(availableOnline()).isEqualTo(16);
        assertThat(availableTotal()).isEqualTo(20);
    }

    @Test
    void interruptAfterTheOnlinePermitReturnsItAndIsNotSaturation() throws InterruptedException {
        halfOpen(circuits);
        onlineLimit().getEventPublisher().onCallPermitted(event -> Thread.currentThread().interrupt());

        Outcome outcome = authorizeOnOtherThread(false);

        assertThat(outcome.thrown()).isInstanceOf(ProviderCallInterruptedException.class);
        assertThat(outcome.interruptedAfter()).isTrue();
        assertThat(availableOnline()).isEqualTo(16);
        assertThat(availableTotal()).isEqualTo(20);
        assertThat(delegate.authorizeCalls.get()).isZero();
        assertHalfOpenPermitsLeft(circuits, 3);
    }

    /** 온라인 상한을 얻는 순간 이미 인터럽트돼 있던 경우. 상한의 실패를 무조건 포화로 보는 구현이면 실패한다. */
    @Test
    void interruptBeforeTheOnlinePermitIsNotSaturation() throws InterruptedException {
        halfOpen(circuits);

        Outcome outcome = authorizeOnOtherThread(true);

        assertThat(outcome.thrown()).isInstanceOf(ProviderCallInterruptedException.class);
        assertThat(outcome.interruptedAfter()).isTrue();
        assertThat(delegate.authorizeCalls.get()).isZero();
        assertThat(availableOnline()).isEqualTo(16);
        assertThat(availableTotal()).isEqualTo(20);
        assertHalfOpenPermitsLeft(circuits, 3);
    }

    @Test
    void rejectionByEitherLimitReturnsTheCircuitPermission() {
        // 온라인 상한만 찬 경우: 전체에는 자리가 남아 있다
        for (int i = 0; i < 16; i++) {
            assertThat(onlineLimit().tryAcquirePermission()).isTrue();
        }
        halfOpen(circuits);
        for (int i = 0; i < 5; i++) {
            assertThat(gateway.authorize(online)).isEqualTo(FULL);
        }
        assertThat(availableTotal()).isEqualTo(20);
        assertHalfOpenPermitsLeft(circuits, 3);

        // 전체 한도만 찬 경우: 온라인 상한에는 자리가 남아 있다
        for (int i = 0; i < 16; i++) {
            onlineLimit().onComplete();
        }
        occupyTotal(20);
        circuits.resetAll();
        halfOpen(circuits);
        for (int i = 0; i < 5; i++) {
            assertThat(gateway.authorize(online)).isEqualTo(FULL);
        }
        assertThat(availableOnline()).isEqualTo(16);
        assertHalfOpenPermitsLeft(circuits, 3);

        assertThat(delegate.authorizeCalls.get()).isZero();
    }

    @Test
    void mixedConcurrentCallsNeverExceedTheLimits() throws Exception {
        AtomicInteger inFlightOnline = new AtomicInteger();
        AtomicInteger inFlightTotal = new AtomicInteger();
        AtomicInteger maxOnline = new AtomicInteger();
        AtomicInteger maxTotal = new AtomicInteger();
        // 모두 거절되거나 상한에 닿지 않고 끝난 실행이 통과하지 않게 센다
        AtomicInteger onlineCalls = new AtomicInteger();
        AtomicInteger posCalls = new AtomicInteger();
        AtomicInteger onlineFull = new AtomicInteger();
        PaymentGateway slow = new FakeGateway() {
            @Override
            public GatewayResult authorize(AuthorizationRequest request) {
                boolean isOnline = request.channel() == Channel.ONLINE;
                (isOnline ? onlineCalls : posCalls).incrementAndGet();
                if (isOnline) {
                    maxOnline.accumulateAndGet(inFlightOnline.incrementAndGet(), Math::max);
                }
                maxTotal.accumulateAndGet(inFlightTotal.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlightTotal.decrementAndGet();
                    if (isOnline) {
                        inFlightOnline.decrementAndGet();
                    }
                }
                return result;
            }
        };
        ResilientPaymentGateway concurrent = new ResilientPaymentGateway(slow, circuits);
        ExecutorService executor = Executors.newFixedThreadPool(50);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int thread = 0; thread < 50; thread++) {
                AuthorizationRequest request = thread < 40 ? online : pos;
                futures.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        GatewayResult outcome = concurrent.authorize(request);
                        if (request.channel() == Channel.ONLINE && FULL.equals(outcome)) {
                            onlineFull.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(onlineCalls.get()).isPositive();
        assertThat(posCalls.get()).isPositive();
        assertThat(onlineFull.get()).isPositive();
        assertThat(maxOnline.get()).isLessThanOrEqualTo(16);
        assertThat(maxTotal.get()).isLessThanOrEqualTo(20);
        assertThat(availableOnline()).isEqualTo(16);
        assertThat(availableTotal()).isEqualTo(20);
    }

    @Test
    void withoutReservationThereIsNoOnlineLimit() {
        ProviderCircuits unreserved = circuits(20, 0);
        ResilientPaymentGateway unreservedGateway = new ResilientPaymentGateway(delegate, unreserved);
        assertThat(unreserved.onlineLimit("A")).isEmpty();
        Bulkhead bulkhead = unreserved.bulkhead("A");

        for (int i = 0; i < 19; i++) {
            assertThat(bulkhead.tryAcquirePermission()).isTrue();
        }
        assertThat(unreservedGateway.authorize(online)).isInstanceOf(GatewayResult.Approved.class);

        assertThat(bulkhead.tryAcquirePermission()).isTrue();
        assertThat(unreservedGateway.authorize(online)).isEqualTo(FULL);
    }
}
