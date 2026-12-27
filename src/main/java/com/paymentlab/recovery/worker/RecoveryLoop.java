package com.paymentlab.recovery.worker;

import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.recovery.application.ProviderHealth;
import com.paymentlab.recovery.application.RecoveryPuller;
import com.paymentlab.recovery.application.RecoveryWorker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 결제사 하나의 복구 루프(설계 5.4, 5.6). 스레드를 모른다. 한 바퀴는 당기기 확인, 작업 처리, 당기기 확인 순서다.
 * lease_owner는 64자 상한이므로 루프마다 UUID 문자열(36자) 하나를 쓴다.
 */
public class RecoveryLoop {

    private static final Logger log = LoggerFactory.getLogger(RecoveryLoop.class);

    private final String provider;
    private final RecoveryWorker worker;
    private final RecoveryPuller puller;
    private final ProviderHealth health;
    private final int maxTasksPerRun;
    private final Clock clock;
    private final String owner = UUID.randomUUID().toString();
    /** 결제사 호출을 인스턴스에서 한 번에 하나로 묶는다. 멈춘 뒤에도 남은 옛 스레드와 새 스레드가 겹칠 수 있다. */
    private final ReentrantLock running = new ReentrantLock();

    public RecoveryLoop(String provider, RecoveryWorker worker, RecoveryPuller puller, ProviderHealth health,
            int maxTasksPerRun, Clock clock) {
        this.provider = provider;
        this.worker = worker;
        this.puller = puller;
        this.health = health;
        this.maxTasksPerRun = maxTasksPerRun;
        this.clock = clock;
    }

    /**
     * 루프를 만들고 그 결제사 회로의 회복(HALF_OPEN에서 CLOSED)을 상태에 잇는다. 회로 이벤트는 결제 요청 스레드에서
     * 오므로 표시만 하고, DB 작업은 루프가 다음 바퀴에서 한다.
     */
    static RecoveryLoop connected(ProviderCircuits circuits, String provider, RecoveryWorker worker,
            RecoveryPuller puller, ProviderHealth health, int maxTasksPerRun, Clock clock) {
        circuits.circuitBreaker(provider).getEventPublisher().onStateTransition(event -> {
            if (event.getStateTransition() == CircuitBreaker.StateTransition.HALF_OPEN_TO_CLOSED) {
                health.circuitClosed(clock.instant());
            }
        });
        return new RecoveryLoop(provider, worker, puller, health, maxTasksPerRun, clock);
    }

    /**
     * 한 바퀴. 쉬지 않고 이어야 하면 true. 예외를 밖으로 내지 않는다.
     * 다른 스레드가 이 루프를 돌리고 있으면 아무것도 하지 않고 false다.
     */
    public boolean runOnce() {
        if (!running.tryLock()) {
            return false;
        }
        try {
            RecoveryPuller.PullResult before = pullIfDue();
            // 하나도 커밋하지 못하고 실패했으면 이번 바퀴에서는 다시 시도하지 않는다
            boolean pullBroken = before != null && before.failed() && before.pulled() == 0;
            RecoveryWorker.RunReport report = worker.runOnce(owner, provider, health);
            // 처리 중에 살아난 것을 알았으면 바로 당긴다
            RecoveryPuller.PullResult after = pullBroken ? null : pullIfDue();
            boolean pulledAfter = after != null && after.pulled() > 0;
            return !report.claimFailed() && !health.suspect()
                    && (report.claimed() == maxTasksPerRun || pulledAfter);
        } catch (RuntimeException e) {
            log.error("복구 루프 실행 실패: provider={}, exception={}", provider, e.getClass().getSimpleName());
            return false;
        } finally {
            running.unlock();
        }
    }

    /** 당기기를 확인할 때가 아니거나 종료로 중단됐으면 null. */
    private RecoveryPuller.PullResult pullIfDue() {
        if (Thread.currentThread().isInterrupted() || !health.pullCheckDue(clock.instant())) {
            return null;
        }
        Instant aliveAt = health.aliveAt();
        RecoveryPuller.PullResult result = puller.pull(provider, aliveAt);
        if (!result.failed() || result.pulled() > 0) {
            health.pullFinished(aliveAt, result.pulled(), result.newerFailure(), clock.instant());
        }
        return result;
    }
}
