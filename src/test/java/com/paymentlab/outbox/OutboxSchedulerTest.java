package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.application.OutboxSender.RunResult;
import com.paymentlab.outbox.worker.OutboxScheduler;
import com.paymentlab.support.FakeOrderService;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** 전송 스레드의 반복, 쉼, 멈춤(Phase 6c 설계 5.6). 쉬는 시간은 업무 시각이 아니므로 실제 시간으로 잰다. */
@TestPropertySource(properties = {"payment.outbox.order-service-token=test-event-token",
        "payment.outbox.sender-enabled=false"})
class OutboxSchedulerTest extends OutboxScenarios {

    private static final FakeOrderService ORDER_SERVICE = new FakeOrderService();
    private static final Duration HOUR = Duration.ofHours(1);

    @DynamicPropertySource
    static void orderService(DynamicPropertyRegistry registry) {
        registry.add("payment.outbox.order-service-url", ORDER_SERVICE::url);
    }

    @AfterAll
    static void closeOrderService() {
        ORDER_SERVICE.close();
    }

    @Autowired
    OutboxSender sender;
    @Autowired
    OutboxProperties properties;

    private static OutboxProperties timing(int senders, Duration poll, Duration pause) {
        return new OutboxProperties("http://localhost:8070", "t", Duration.ofMillis(300), Duration.ofSeconds(2),
                senders, 10, poll, Duration.ofSeconds(30), pause, true);
    }

    /** 부를 때마다 시각을 남기고, 몇 번째 호출인지에 따라 답하는 전송자. */
    private static OutboxSender fakeSender(List<Long> calls, IntFunction<RunResult> answer) {
        OutboxSender fake = mock(OutboxSender.class);
        when(fake.runOnce()).thenAnswer(invocation -> {
            calls.add(System.nanoTime());
            return answer.apply(calls.size());
        });
        return fake;
    }

    @Test
    void moreRunsAgainWithoutRest() {
        List<Long> calls = new CopyOnWriteArrayList<>();
        OutboxScheduler scheduler = new OutboxScheduler(
                fakeSender(calls, n -> n < 5 ? RunResult.MORE : RunResult.IDLE), timing(1, HOUR, HOUR));
        try {
            scheduler.start();

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(calls).hasSize(5));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void unavailableRestsForPauseOnFailure() {
        List<Long> calls = new CopyOnWriteArrayList<>();
        // 두 번째 뒤로는 IDLE이라 한 시간을 쉰다
        OutboxScheduler scheduler = new OutboxScheduler(
                fakeSender(calls, n -> n == 1 ? RunResult.UNAVAILABLE : RunResult.IDLE),
                timing(1, HOUR, Duration.ofMillis(700)));
        try {
            scheduler.start();

            await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() >= 2);
            assertThat(Duration.ofNanos(calls.get(1) - calls.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(700));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void idleRestsForPollInterval() {
        List<Long> calls = new CopyOnWriteArrayList<>();
        OutboxScheduler scheduler = new OutboxScheduler(fakeSender(calls, n -> RunResult.IDLE),
                timing(1, Duration.ofMillis(300), HOUR));
        try {
            scheduler.start();

            await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() >= 3);
            assertThat(Duration.ofNanos(calls.get(2) - calls.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(600));
        } finally {
            scheduler.stop();
        }
    }

    /** 예외와 Error가 나도 계속 돌고, 쉬는 시간은 실패의 것이다. */
    @Test
    void keepsRunningAfterExceptions() {
        List<Long> calls = new CopyOnWriteArrayList<>();
        OutboxScheduler scheduler = new OutboxScheduler(fakeSender(calls, n -> {
            if (n == 1) {
                throw new IllegalStateException("DB 오류 재현");
            }
            if (n == 2) {
                throw new AssertionError("Error 재현");
            }
            return RunResult.IDLE;
        }), timing(1, HOUR, Duration.ofMillis(300)));
        try {
            scheduler.start();

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(calls).hasSize(3));
            assertThat(Duration.ofNanos(calls.get(1) - calls.get(0))).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void runsOnNamedThreadsAndCanRestart() {
        List<String> threads = new CopyOnWriteArrayList<>();
        OutboxSender fake = mock(OutboxSender.class);
        when(fake.runOnce()).thenAnswer(invocation -> {
            threads.add(Thread.currentThread().getName());
            return RunResult.IDLE;
        });
        OutboxScheduler scheduler = new OutboxScheduler(fake, timing(3, HOUR, HOUR));
        try {
            scheduler.start();
            scheduler.start();
            await().atMost(Duration.ofSeconds(5)).until(() -> threads.size() == 3);
            assertThat(threads).containsExactlyInAnyOrder("outbox-1", "outbox-2", "outbox-3");
            assertThat(scheduler.isRunning()).isTrue();
            assertThat(scheduler.isAutoStartup()).isFalse();

            scheduler.stop();

            assertThat(scheduler.isRunning()).isFalse();
            awaitNoOutboxThreads();
            scheduler.start();
            await().atMost(Duration.ofSeconds(5)).until(() -> threads.size() == 6);
        } finally {
            scheduler.stop();
        }
    }

    /** 전송 도중 멈춰 선점이 남은 이벤트는 기한이 지난 뒤 다시 나가 SENT가 된다. */
    @Test
    void stopDuringSendLeavesTheEventToBeResent() throws InterruptedException {
        long first = insertPaidEvent(1);
        long second = insertPaidEvent(2);
        CountDownLatch sending = new CountDownLatch(1);
        ORDER_SERVICE.reset();
        ORDER_SERVICE.delay(Duration.ofMillis(1_500));
        ORDER_SERVICE.onRequest(request -> sending.countDown());
        OutboxScheduler scheduler = new OutboxScheduler(sender, timing(1, Duration.ofMillis(100), HOUR));
        try {
            scheduler.start();
            assertThat(sending.await(10, TimeUnit.SECONDS)).isTrue();

            long started = System.nanoTime();
            scheduler.stop();

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            awaitNoOutboxThreads();
            assertThat(states()).containsExactly("PENDING", "PENDING");
            // 끊긴 전송은 실패로 세지 않고 선점을 남긴다
            assertThat(row(first)).containsEntry("attempt_count", 0);
            assertThat(row(first).get("lease_owner")).isNotNull();
            assertThat(ORDER_SERVICE.received()).hasSize(1);

            ORDER_SERVICE.delay(Duration.ZERO);
            testTime.advance(properties.lease().plusSeconds(1));
            scheduler.start();

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(states())
                    .containsExactly("SENT", "SENT"));
            assertThat(row(second)).containsEntry("attempt_count", 1);
        } finally {
            scheduler.stop();
        }
    }

    /** awaitTermination은 스레드가 완전히 끝나기 직전에 돌아올 수 있어 잠깐 기다린다. */
    private static void awaitNoOutboxThreads() {
        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(outboxThreads()).isEmpty());
    }

    private static List<String> outboxThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith("outbox-"))
                .toList();
    }
}
