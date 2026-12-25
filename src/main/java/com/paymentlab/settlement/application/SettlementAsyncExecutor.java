package com.paymentlab.settlement.application;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 정산 작업의 비동기 실행기(4d 설계 5.6). 여유(slot)가 스레드 수만큼 있고, 일을 맡기기 전에 먼저 잡아야 한다.
 * 여유 없이는 맡길 수 없으므로 일이 앞의 일 뒤에서 기다리지 않는다. 스레드는 데몬이고 앱이 내려갈 때 돌던 작업을
 * 기다리지 않는다. 그 실행은 RUNNING으로 남거나(lease가 지나면 중단 처리된다) 본문이 예외를 만나 FAILED로 기록된다.
 *
 * <p>Spring의 TaskExecutor 자동 구성이 물러나지 않게 {@code java.util.concurrent.Executor}를 구현하지 않는다.
 */
@Component
public class SettlementAsyncExecutor {

    private final Semaphore slots;
    /**
     * 동시에 도는 일의 수는 여유가 막는다. 내부 대기열은 여유를 놓은 스레드가 다음 일을 집기까지의 짧은 틈에만 쓰인다.
     */
    private final ExecutorService threads;

    @Autowired
    public SettlementAsyncExecutor(SettlementProperties properties) {
        this(properties.job().asyncThreads());
    }

    public SettlementAsyncExecutor(int threads) {
        this.slots = new Semaphore(threads);
        this.threads = Executors.newFixedThreadPool(threads,
                Thread.ofPlatform().daemon().name("settlement-async-", 1).factory());
    }

    /** 여유 하나를 잡는다. 없으면 false. */
    public boolean tryReserve() {
        return slots.tryAcquire();
    }

    /** 잡았지만 일을 맡기지 않은 여유를 놓는다. */
    public void release() {
        slots.release();
    }

    /** 잡아 둔 여유로 돌리고 끝나면 놓는다. 맡기지 못하고 예외를 던질 때도 놓는다. */
    public void execute(Runnable task) {
        try {
            threads.execute(() -> {
                try {
                    task.run();
                } finally {
                    release();
                }
            });
        } catch (RuntimeException | Error e) {
            release();
            throw e;
        }
    }

    /** 새 일을 받지 않는다. 돌던 작업은 기다리지도 끊지도 않는다. */
    @PreDestroy
    void shutdown() {
        threads.shutdown();
    }
}
