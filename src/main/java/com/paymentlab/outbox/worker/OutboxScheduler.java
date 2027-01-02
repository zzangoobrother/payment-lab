package com.paymentlab.outbox.worker;

import com.paymentlab.outbox.OutboxProperties;
import com.paymentlab.outbox.application.OutboxSender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;

/**
 * 전송 전용 스레드들이 {@link OutboxSender#runOnce()}를 반복한다(Phase 6c 설계 5.6). 이어야 하면 쉬지 않고, 보낼 것이
 * 없으면 poll-interval, 주문 서비스가 응답하지 않거나 실행이 실패하면 pause-on-failure 동안 쉰다.
 *
 * <p>시작과 멈춤은 RecoveryScheduler를 따른다. 앱이 요청을 받을 준비가 된 뒤에 시작하고, SmartLifecycle의 멈춤이 빈을
 * 없애기 전에 불리므로 DataSource가 닫히기 전에 스레드가 정리된다.
 */
public class OutboxScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    /** 멈출 때 스레드가 끝나기를 기다리는 전체 상한. */
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(5);

    private final OutboxSender sender;
    private final OutboxProperties properties;
    /** 돌고 있지 않으면 비어 있다. */
    private final List<ExecutorService> executors = new ArrayList<>();
    /** 마지막 실행의 중단 표시. 실행마다 새로 만들어, 제한 시간을 넘겨 남은 옛 스레드는 다시 시작해도 멈춘 채다. */
    private AtomicBoolean stopping = new AtomicBoolean();

    public OutboxScheduler(OutboxSender sender, OutboxProperties properties) {
        this.sender = sender;
        this.properties = properties;
    }

    @Override
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!executors.isEmpty()) {
            return;
        }
        AtomicBoolean stopped = new AtomicBoolean();
        stopping = stopped;
        for (int i = 1; i <= properties.senders(); i++) {
            ExecutorService executor = Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().name("outbox-" + i).daemon().factory());
            executor.execute(() -> run(stopped));
            executors.add(executor);
        }
    }

    /** 컨텍스트가 뜨는 도중이 아니라 준비가 끝났을 때 시작한다. */
    @Override
    public boolean isAutoStartup() {
        return false;
    }

    /** 새 선점을 멈추고 스레드를 중단시킨 뒤 끝나기를 기다린다. 못 끝낸 선점은 만료 뒤 다시 나간다. */
    @Override
    public synchronized void stop() {
        stopping.set(true);
        executors.forEach(ExecutorService::shutdownNow);
        // 스레드 종료 대기는 업무 시각이 아니므로 주입한 Clock을 쓰지 않는다(테스트 시계는 흐르지 않는다)
        long deadline = System.nanoTime() + SHUTDOWN_WAIT.toNanos();
        try {
            for (ExecutorService executor : executors) {
                if (!executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.warn("전송 스레드가 제한 시간 안에 끝나지 않았습니다");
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

    private void run(AtomicBoolean stopped) {
        while (!stopped.get() && !Thread.currentThread().isInterrupted()) {
            Duration rest = runOnce();
            if (rest.isZero() || stopped.get()) {
                continue;
            }
            try {
                Thread.sleep(rest);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 한 바퀴를 돌고 쉴 시간을 돌려준다. 예외가 밖으로 나가면 반복이 끝나므로 무엇이든 여기서 잡는다. */
    private Duration runOnce() {
        try {
            return switch (sender.runOnce()) {
                case MORE -> Duration.ZERO;
                case IDLE -> properties.pollInterval();
                case UNAVAILABLE -> properties.pauseOnFailure();
            };
        } catch (Throwable e) {
            log.error("결제 이벤트 전송 실행 실패: exception={}", e.getClass().getSimpleName());
            return properties.pauseOnFailure();
        }
    }
}
