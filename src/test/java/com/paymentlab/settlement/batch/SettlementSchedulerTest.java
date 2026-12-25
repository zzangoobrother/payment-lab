package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

import com.paymentlab.settlement.application.SettlementConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 일별 체인의 전용 스레드(4d 설계 5.4). 워커는 대역이다. */
class SettlementSchedulerTest {

    private static final Duration INTERVAL = Duration.ofMillis(300);

    private final DailyChainWorker worker = mock(DailyChainWorker.class);

    @Test
    void nextTickStartsOnlyAfterTheIntervalFromTheEndOfThePreviousOne() throws Exception {
        List<Long> starts = new CopyOnWriteArrayList<>();
        List<Long> ends = new CopyOnWriteArrayList<>();
        List<String> owners = new CopyOnWriteArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        doAnswer(invocation -> {
            starts.add(System.nanoTime());
            owners.add(invocation.getArgument(0));
            second.countDown();
            if (starts.size() == 1) {
                started.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            ends.add(System.nanoTime());
            return null;
        }).when(worker).runOnce(anyString());
        SettlementScheduler scheduler = new SettlementScheduler(worker, INTERVAL);
        scheduler.start();
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            // 간격의 세 배가 지나도록 붙잡아도 겹쳐 시작하지 않는다
            assertThat(second.await(1, TimeUnit.SECONDS)).isFalse();
            assertThat(starts).hasSize(1);

            release.countDown();

            assertThat(second.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(starts.get(1) - ends.get(0)).isGreaterThanOrEqualTo(INTERVAL.toNanos());
            assertThat(owners.get(1)).isEqualTo(owners.get(0)).hasSize(36);
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    @Test
    void failingTickDoesNotStopLaterTicks() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch third = new CountDownLatch(3);
        doAnswer(invocation -> {
            int call = calls.incrementAndGet();
            third.countDown();
            if (call == 1) {
                throw new IllegalStateException("첫 주기 실패");
            }
            if (call == 2) {
                throw new AssertionError("둘째 주기 실패");
            }
            return null;
        }).when(worker).runOnce(anyString());
        SettlementScheduler scheduler = new SettlementScheduler(worker, Duration.ofMillis(20));
        scheduler.start();
        try {
            assertThat(third.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void shutdownDoesNotWaitForARunningTick() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        // 둘째 주기가 시작하면 풀린다
        CountDownLatch again = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> interrupted = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() > 1) {
                again.countDown();
            }
            started.countDown();
            try {
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                interrupted.add(false);
            } catch (InterruptedException e) {
                interrupted.add(true);
            }
            finished.countDown();
            return null;
        }).when(worker).runOnce(anyString());
        SettlementScheduler scheduler = new SettlementScheduler(worker, Duration.ofMillis(20));
        scheduler.start();
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            long before = System.nanoTime();
            scheduler.stop();

            assertThat(System.nanoTime() - before).isLessThan(Duration.ofSeconds(5).toNanos());
            assertThat(scheduler.isRunning()).isFalse();
            assertThat(finished.getCount()).isEqualTo(1);
            release.countDown();
            assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
            // 돌던 주기를 끊지 않고, 다음 주기는 시작하지 않는다
            assertThat(interrupted).containsExactly(false);
            assertThat(again.await(200, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(mockingDetails(worker).getInvocations()).hasSize(1);
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    @Test
    void restartedSchedulerUsesANewOwnerSoItCannotOverlapTheOldTick() throws Exception {
        List<String> owners = new CopyOnWriteArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        doAnswer(invocation -> {
            owners.add(invocation.getArgument(0));
            second.countDown();
            if (owners.size() == 1) {
                started.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(worker).runOnce(anyString());
        SettlementScheduler scheduler = new SettlementScheduler(worker, Duration.ofMillis(20));
        scheduler.start();
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            // 앞 주기가 아직 도는 채 멈췄다 다시 시작한다
            scheduler.stop();
            scheduler.start();

            assertThat(second.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(owners.get(1)).hasSize(36).isNotEqualTo(owners.get(0));
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    @Test
    void ticksOnlyBetweenStartAndStop() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        doAnswer(invocation -> {
            called.countDown();
            return null;
        }).when(worker).runOnce(anyString());
        SettlementScheduler scheduler = new SettlementScheduler(worker, Duration.ofMillis(20));
        try {
            // 간격의 열 배를 기다려도 start() 전에는 돌지 않는다
            assertThat(called.await(200, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(scheduler.isRunning()).isFalse();

            scheduler.start();

            assertThat(scheduler.isRunning()).isTrue();
            assertThat(called.await(10, TimeUnit.SECONDS)).isTrue();

            // 컨텍스트가 멈췄다 다시 시작해도 주기가 돈다
            scheduler.stop();
            CountDownLatch again = new CountDownLatch(1);
            doAnswer(invocation -> {
                again.countDown();
                return null;
            }).when(worker).runOnce(anyString());
            scheduler.start();
            assertThat(again.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void schedulerBeanExistsOnlyWhenEnabled() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(SettlementConfig.class, SettlementSchedulingConfig.class)
                .withBean(DailyChainWorker.class, () -> worker);

        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(SettlementScheduler.class));
        runner.withPropertyValues("settlement.schedule.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(SettlementScheduler.class));
        runner.withPropertyValues("settlement.schedule.enabled=true", "settlement.schedule.start-date=2026-12-16")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(SettlementScheduler.class));
    }
}
