package com.paymentlab.settlement.batch;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 일별 체인의 주기를 전용 스레드 하나에서 돌린다(4d 설계 5.4). 간격은 앞 주기가 끝난 시각부터 재므로 주기가 겹치지
 * 않고, 주기가 길어져도 공용 스케줄 스레드를 잡지 않는다. owner는 시작할 때마다 하나인 UUID 문자열이다. 멈추기
 * 전의 주기가 아직 돌고 있으면 다시 시작한 뒤의 주기는 lease를 얻지 못해 겹치지 않는다.
 *
 * <p>SmartLifecycle이라 컨텍스트가 다 뜬 뒤에 시작한다. 멈춘 뒤 다시 시작할 수 있어 실행기는 시작할 때마다 만든다.
 */
public class SettlementScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SettlementScheduler.class);

    private final DailyChainWorker worker;
    private final Duration pollInterval;
    /** 돌고 있지 않으면 null이다. */
    private ScheduledExecutorService executor;

    public SettlementScheduler(DailyChainWorker worker, Duration pollInterval) {
        this.worker = worker;
        this.pollInterval = pollInterval;
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("settlement-schedule").daemon().factory());
        long interval = pollInterval.toNanos();
        String owner = UUID.randomUUID().toString();
        executor.scheduleWithFixedDelay(() -> tick(owner), interval, interval, TimeUnit.NANOSECONDS);
    }

    /**
     * 다음 주기만 막는다. 돌던 주기는 기다리지도 끊지도 않는다. 인터럽트는 도는 작업의 트랜잭션을 깨뜨리고, 남은
     * 실행은 lease가 지나면 다음 작업이 정리한다.
     */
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
    private void tick(String owner) {
        try {
            worker.runOnce(owner);
        } catch (Throwable e) {
            log.error("일별 체인의 주기 실행 실패: exception={}", e.getClass().getSimpleName());
        }
    }
}
