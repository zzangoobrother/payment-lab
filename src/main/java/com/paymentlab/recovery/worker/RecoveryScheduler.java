package com.paymentlab.recovery.worker;

import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.recovery.application.ProviderHealth;
import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.application.RecoveryPuller;
import com.paymentlab.recovery.application.RecoveryWorker;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;

/**
 * 결제사마다 복구 루프 하나를 전용 스레드에서 돌린다(설계 5.1). 한 결제사의 조회가 길어져도 다른 결제사의 복구는
 * 계속된다. 간격은 앞 실행이 끝난 시각부터 재고, 루프가 이어야 한다고 하면 쉬지 않고 돈다.
 *
 * <p>앱이 요청을 받을 준비가 된 뒤에 시작한다. SmartLifecycle의 멈춤은 빈을 없애기 전에 불리므로 DataSource가
 * 닫히기 전에 스레드가 정리된다.
 */
public class RecoveryScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RecoveryScheduler.class);

    /** 멈출 때 스레드가 끝나기를 기다리는 전체 상한. */
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(5);

    private final Map<String, RecoveryLoop> loops = new LinkedHashMap<>();
    private final Duration pollInterval;
    /** 돌고 있지 않으면 비어 있다. */
    private final List<ScheduledExecutorService> executors = new ArrayList<>();
    /** 마지막 실행의 중단 표시. 실행마다 새로 만들어, 제한 시간을 넘겨 남은 옛 스레드는 다시 시작해도 멈춘 채다. */
    private AtomicBoolean stopping = new AtomicBoolean();

    public RecoveryScheduler(RecoveryWorker worker, RecoveryPuller puller, ProviderCircuits circuits,
            RecoveryProperties properties, Clock clock) {
        this.pollInterval = properties.pollInterval();
        for (String provider : circuits.providers()) {
            loops.put(provider, RecoveryLoop.connected(circuits, provider, worker, puller,
                    new ProviderHealth(properties.probeInterval()), properties.maxTasksPerRun(), clock));
        }
    }

    @Override
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!executors.isEmpty()) {
            return;
        }
        AtomicBoolean stopped = new AtomicBoolean();
        stopping = stopped;
        loops.forEach((provider, loop) -> {
            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("recovery-" + provider).daemon().factory());
            executor.scheduleWithFixedDelay(() -> tick(provider, loop, stopped), 0, pollInterval.toNanos(),
                    TimeUnit.NANOSECONDS);
            executors.add(executor);
        });
    }

    /** 컨텍스트가 뜨는 도중이 아니라 준비가 끝났을 때 시작한다. */
    @Override
    public boolean isAutoStartup() {
        return false;
    }

    /** 이어 달리기를 멈추고 스레드를 중단시킨 뒤 끝나기를 기다린다. */
    @Override
    public synchronized void stop() {
        stopping.set(true);
        executors.forEach(ScheduledExecutorService::shutdownNow);
        // 스레드 종료 대기는 업무 시각이 아니므로 주입한 Clock을 쓰지 않는다(테스트 시계는 흐르지 않는다)
        long deadline = System.nanoTime() + SHUTDOWN_WAIT.toNanos();
        try {
            for (ScheduledExecutorService executor : executors) {
                if (!executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.warn("복구 스레드가 제한 시간 안에 끝나지 않았습니다");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executors.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !executors.isEmpty();
    }

    /** 예외가 밖으로 나가면 뒤의 주기가 모두 멈추므로 무엇이든 여기서 잡는다. */
    private void tick(String provider, RecoveryLoop loop, AtomicBoolean stopped) {
        try {
            boolean more = true;
            while (more && !stopped.get() && !Thread.currentThread().isInterrupted()) {
                more = loop.runOnce();
            }
        } catch (Throwable e) {
            log.error("복구 루프 주기 실행 실패: provider={}, exception={}", provider, e.getClass().getSimpleName());
        }
    }
}
