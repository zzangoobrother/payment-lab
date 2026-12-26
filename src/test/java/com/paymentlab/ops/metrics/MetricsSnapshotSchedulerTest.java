package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MetricsSnapshotSchedulerTest {

    private static final Duration HOUR = Duration.ofHours(1);
    private static final Duration SHORT = Duration.ofMillis(10);

    private MetricsSnapshotScheduler scheduler;

    @AfterEach
    void stopScheduler() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    private void start(Duration interval, Duration settlementInterval, SnapshotGroup... groups) {
        start(interval, settlementInterval,
                new MetricsSnapshotRefresher(List.of(groups), new SimpleMeterRegistry(), Clock.systemUTC()));
    }

    private void start(Duration interval, Duration settlementInterval, MetricsSnapshotRefresher refresher) {
        scheduler = new MetricsSnapshotScheduler(refresher,
                new MetricsSnapshotProperties(true, interval, settlementInterval));
        scheduler.start();
    }

    private static SnapshotGroup group(Cadence cadence, Runnable action) {
        return new SnapshotGroup() {
            @Override
            public String name() {
                return cadence.name();
            }

            @Override
            public Cadence cadence() {
                return cadence;
            }

            @Override
            public void refresh(Instant now) {
                action.run();
            }
        };
    }

    @Test
    void schedulerSurvivesErrorAndRunsAgain() throws InterruptedException {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch second = new CountDownLatch(1);
        // 묶음의 실패는 refresher가 잡으므로, 스케줄러의 가드는 refresh 자체가 던져야 확인된다
        start(SHORT, HOUR, new MetricsSnapshotRefresher(List.of(), new SimpleMeterRegistry(), Clock.systemUTC()) {
            @Override
            void refresh(Cadence cadence) {
                if (cadence != Cadence.FAST) {
                    return;
                }
                if (runs.incrementAndGet() == 1) {
                    throw new AssertionError("첫 실행 실패");
                }
                second.countDown();
            }
        });

        assertThat(second.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void firstRunIsImmediate() throws InterruptedException {
        CountDownLatch fast = new CountDownLatch(1);
        CountDownLatch slow = new CountDownLatch(1);

        start(HOUR, HOUR, group(Cadence.FAST, fast::countDown), group(Cadence.SLOW, slow::countDown));

        assertThat(fast.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(slow.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void stopPreventsFurtherRuns() throws InterruptedException {
        AtomicReference<Thread> thread = new AtomicReference<>();
        CountDownLatch first = new CountDownLatch(1);
        start(SHORT, HOUR, group(Cadence.FAST, () -> {
            thread.set(Thread.currentThread());
            first.countDown();
        }));
        assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.get().getName()).isEqualTo("metrics-snapshot");
        assertThat(thread.get().isDaemon()).isTrue();

        scheduler.stop();

        // 실행 스레드가 끝나면 다음 주기는 돌 수 없다
        assertThat(thread.get().join(Duration.ofSeconds(5))).isTrue();
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void rejectsNonPositiveIntervals() {
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofSeconds(-1))) {
            assertThatThrownBy(() -> new MetricsSnapshotProperties(true, invalid, HOUR))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("payment.metrics.snapshot.interval");
            assertThatThrownBy(() -> new MetricsSnapshotProperties(true, HOUR, invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("payment.metrics.snapshot.settlement-interval");
        }
    }
}
