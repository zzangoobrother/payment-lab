package com.paymentlab.recovery.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.application.RecoveryPuller;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.support.MutableClock;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/** 스케줄러를 켠 별도 컨텍스트. 종료 시 컨텍스트를 닫아 공유 DB를 계속 폴링하지 않게 한다. */
@TestPropertySource(properties = {"payment.recovery.enabled=true", "payment.recovery.poll-interval=200ms"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RecoverySchedulerTest extends RecoveryScenarios {

    @Autowired
    RecoveryScheduler contextScheduler;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    RecoveryPuller puller;
    @Autowired
    RecoveryProperties properties;

    @Test
    void schedulerAutomaticallyRecoversDueTask() throws InterruptedException {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));

        Instant deadline = Instant.now().plusSeconds(10);
        while (Instant.now().isBefore(deadline) && !"PAID".equals(paymentStatus(s.paymentId()))) {
            Thread.sleep(100);
        }

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void blockedProviderDoesNotBlockTheOther() throws InterruptedException {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            InquiryRequest request = invocation.getArgument(0);
            if ("A".equals(request.provider())) {
                blocked.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());
        Sending a = prepareSending("O-A", "token");
        authorizeAtGateway(a);
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        Sending b = prepareSending("O-B", "token");
        routePolicies.restoreSeed();
        authorizeAtGateway(b);

        try {
            testTime.advance(Duration.ofSeconds(10));
            assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();

            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertThat(paymentStatus(b.paymentId())).isEqualTo("PAID"));
            assertThat(paymentStatus(a.paymentId())).isNotEqualTo("PAID");
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(paymentStatus(a.paymentId())).isEqualTo("PAID"));
    }

    @Test
    void keepsRunningWithoutRestWhileFullAndAlive() {
        RecoveryWorker fullWorker = mock(RecoveryWorker.class);
        AtomicInteger runs = new AtomicInteger();
        when(fullWorker.runOnce(anyString(), anyString(), any())).thenAnswer(invocation -> {
            // 다섯 번째 바퀴에서 비었다고 답해 이어 달리기를 끝낸다
            boolean full = "A".equals(invocation.getArgument(1)) && runs.incrementAndGet() < 5;
            return new RecoveryWorker.RunReport(full ? properties.maxTasksPerRun() : 0, false);
        });
        RecoveryPuller idlePuller = mock(RecoveryPuller.class);
        when(idlePuller.pull(anyString(), any())).thenReturn(new RecoveryPuller.PullResult(0, false, false));
        // 고정 간격이 1시간이라 첫 실행 뒤의 호출은 이어 달리기로만 생긴다
        RecoveryProperties hourly = new RecoveryProperties(true, Duration.ofHours(1), properties.maxTasksPerRun(),
                properties.taskLease(), properties.alertAfter(), properties.maxApplyFailures(),
                properties.probeInterval());
        RecoveryScheduler scheduler = new RecoveryScheduler(fullWorker, idlePuller, providerCircuits, hourly,
                testTime.clock());
        // 회로가 닫히면 살아남이 된다. 의심 상태에서는 잇지 않는다
        var circuit = providerCircuits.circuitBreaker("A");
        circuit.transitionToOpenState();
        circuit.transitionToHalfOpenState();
        circuit.transitionToClosedState();

        try {
            scheduler.start();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(runs.get()).isEqualTo(5));
            verify(idlePuller, atLeastOnce()).pull(anyString(), any());
        } finally {
            scheduler.stop();
        }
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void closingTheContextStopsContinuousRuns() {
        // 테스트 프레임워크가 관리하는 컨텍스트는 닫을 수 없어, 같은 협력 객체로 만든 스케줄러를 따로 올려 닫는다
        contextScheduler.stop();
        MutableClock clock = (MutableClock) testTime.clock();
        AtomicInteger inquiries = new AtomicInteger();
        doAnswer(invocation -> {
            inquiries.incrementAndGet();
            // 다시 예약된 작업이 곧바로 실행할 시각이 되게 해 일이 끝없이 생기게 한다
            clock.advance(Duration.ofHours(1));
            // 인터럽트를 삼키는 라이브러리가 있어도 이어 달리기는 멈춰야 한다
            Thread.interrupted();
            return new InquiryResult.NotFound();
        }).when(gateway).inquire(any());
        for (int i = 0; i <= properties.maxTasksPerRun(); i++) {
            prepareSending("O-" + i, "token");
        }
        testTime.advance(Duration.ofSeconds(10));
        // 자원을 정리하는 시점(DataSource가 닫히는 단계)에 남아 있는 복구 스레드를 기록한다
        AtomicReference<List<String>> aliveAtDestroy = new AtomicReference<>();
        GenericApplicationContext own = new GenericApplicationContext();
        own.registerBean("resource", DisposableBean.class,
                () -> () -> aliveAtDestroy.set(recoveryThreads()));
        own.registerBean(RecoveryScheduler.class, () -> new RecoveryScheduler(worker, puller, providerCircuits,
                properties, testTime.clock()));
        try {
            own.refresh();
            own.getBean(RecoveryScheduler.class).start();
            await().atMost(Duration.ofSeconds(10))
                    .until(() -> inquiries.get() > 5 * properties.maxTasksPerRun());
            assertThat(recoveryThreads()).containsExactlyInAnyOrder("recovery-A", "recovery-B");

            // 닫기는 5초 안에 끝나야 한다
            CompletableFuture<Void> closing = CompletableFuture.runAsync(own::close);
            await().atMost(Duration.ofSeconds(5)).until(closing::isDone);
            closing.join();

            assertThat(aliveAtDestroy.get()).isEmpty();
            assertThat(recoveryThreads()).isEmpty();
        } finally {
            own.close();
            // 뒤의 테스트가 쓰도록 되돌린다. 남은 작업은 끝내 두어 배경에서 처리할 것이 없게 한다
            reset(gateway);
            jdbcTemplate.update("UPDATE recovery_task SET state = 'DONE' WHERE state = 'PENDING'");
            contextScheduler.start();
        }
    }

    @Test
    void restartDoesNotReviveAThreadThatOutlivedStop() throws InterruptedException {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> oldThread = new AtomicReference<>();
        AtomicInteger oldRuns = new AtomicInteger();
        RecoveryWorker stubbornWorker = mock(RecoveryWorker.class);
        when(stubbornWorker.runOnce(anyString(), anyString(), any())).thenAnswer(invocation -> {
            if (!"A".equals(invocation.getArgument(1))) {
                return new RecoveryWorker.RunReport(0, false);
            }
            oldThread.compareAndSet(null, Thread.currentThread());
            if (Thread.currentThread() != oldThread.get()) {
                return new RecoveryWorker.RunReport(0, false);
            }
            if (oldRuns.incrementAndGet() == 1) {
                blocked.countDown();
                // 인터럽트를 삼키며 종료 대기 시간을 넘겨 버티는 호출
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException e) {
                        // 버린다
                    }
                }
            }
            return new RecoveryWorker.RunReport(properties.maxTasksPerRun(), false);
        });
        RecoveryPuller idlePuller = mock(RecoveryPuller.class);
        when(idlePuller.pull(anyString(), any())).thenReturn(new RecoveryPuller.PullResult(0, false, false));
        RecoveryProperties hourly = new RecoveryProperties(true, Duration.ofHours(1), properties.maxTasksPerRun(),
                properties.taskLease(), properties.alertAfter(), properties.maxApplyFailures(),
                properties.probeInterval());
        RecoveryScheduler scheduler = new RecoveryScheduler(stubbornWorker, idlePuller, providerCircuits, hourly,
                testTime.clock());
        var circuit = providerCircuits.circuitBreaker("A");
        circuit.transitionToOpenState();
        circuit.transitionToHalfOpenState();
        circuit.transitionToClosedState();

        try {
            scheduler.start();
            assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();
            scheduler.stop();
            assertThat(oldThread.get().isAlive()).isTrue();
            scheduler.start();
            release.countDown();

            await().atMost(Duration.ofSeconds(5)).until(() -> !oldThread.get().isAlive());
            assertThat(oldRuns.get()).isEqualTo(1);
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    private static List<String> recoveryThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith("recovery-"))
                .toList();
    }
}
