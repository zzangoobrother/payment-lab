package com.paymentlab.ops.metrics;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 주기 집계를 전용 데몬 스레드 하나에서 돌린다(설계 5.7). 공용 스케줄 스레드를 잡지 않는다.
 * 첫 실행은 시작 직후이고, 간격은 앞 실행이 끝난 시각부터 잰다.
 */
class MetricsSnapshotScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(MetricsSnapshotScheduler.class);

    private final MetricsSnapshotRefresher refresher;
    private final MetricsSnapshotProperties properties;
    /** 돌고 있지 않으면 null이다. */
    private ScheduledExecutorService executor;

    MetricsSnapshotScheduler(MetricsSnapshotRefresher refresher, MetricsSnapshotProperties properties) {
        this.refresher = refresher;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("metrics-snapshot").daemon().factory());
        schedule(Cadence.FAST, properties.interval());
        schedule(Cadence.SLOW, properties.settlementInterval());
    }

    private void schedule(Cadence cadence, Duration interval) {
        executor.scheduleWithFixedDelay(() -> tick(cadence), 0, interval.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** 다음 주기만 막는다. 돌던 집계는 기다리지도 끊지도 않는다. */
    @Override
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        executor = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }

    /** 예외가 밖으로 나가면 뒤의 주기가 모두 멈추므로 무엇이든 여기서 잡는다. */
    private void tick(Cadence cadence) {
        try {
            refresher.refresh(cadence);
        } catch (Throwable e) {
            log.error("지표 집계 주기 실행 실패: exception={}", e.getClass().getName());
        }
    }
}
