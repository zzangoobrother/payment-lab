package com.paymentlab.outbox.application;

import com.paymentlab.outbox.OutboxProperties;
import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.outbox.adapter.OrderEventClient.SendResult;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.outbox.infrastructure.OutboxStore.ClaimedEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 전송 한 바퀴(Phase 6c 설계 5.6): 선점(짧은 TX), 하나씩 전송(TX 밖), 이벤트마다 결과 기록(짧은 TX). 스레드를 모른다.
 * 트랜잭션을 열지 않으므로 전송을 기다리는 동안 DB 커넥션을 쥐지 않는다.
 *
 * <p>DB 예외는 잡지 않고 밖으로 낸다. 기록하지 못한 이벤트는 선점이 만료된 뒤 다시 나간다.
 */
public class OutboxSender {

    public enum RunResult {
        /** 보낼 것이 없다. */
        IDLE,
        /** 처리한 것이 있다. 보낸 이벤트의 다음 순번이 바로 보낼 수 있게 됐을 수 있어 쉬지 않는다. */
        MORE,
        /** 주문 서비스가 응답하지 않는다. */
        UNAVAILABLE
    }

    private static final Logger log = LoggerFactory.getLogger(OutboxSender.class);
    private static final String SENDS = "payment.outbox.sends";
    /** 실패 횟수에 따른 대기. 마지막 값이 상한이고 횟수 제한은 없다. */
    private static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(1), Duration.ofSeconds(5),
            Duration.ofSeconds(15), Duration.ofSeconds(30));

    private final OutboxStore store;
    private final OrderEventClient client;
    private final OutboxProperties properties;
    private final Clock clock;
    private final Counter sent;
    private final Counter parked;
    private final Counter retried;

    public OutboxSender(OutboxStore store, OrderEventClient client, OutboxProperties properties, Clock clock,
            MeterRegistry registry) {
        this.store = store;
        this.client = client;
        this.properties = properties;
        this.clock = clock;
        this.sent = counter(registry, "SENT");
        this.parked = counter(registry, "PARKED");
        this.retried = counter(registry, "RETRY");
    }

    private static Counter counter(MeterRegistry registry, String result) {
        return Counter.builder(SENDS)
                .description("DB에 기록한 결제 이벤트 전송 결과의 수(선점을 잃어 무시한 결과는 뺀다)")
                .tag("result", result)
                .register(registry);
    }

    public RunResult runOnce() {
        // 선점마다 새 값이라, 같은 스레드의 앞 바퀴가 남긴 선점도 남의 것으로 본다
        String owner = UUID.randomUUID().toString();
        List<ClaimedEvent> events = store.claim(owner, clock.instant(), properties.lease(), properties.batchSize());
        if (events.isEmpty()) {
            return RunResult.IDLE;
        }
        for (int i = 0; i < events.size(); i++) {
            ClaimedEvent event = events.get(i);
            // 멈추는 중이면 선점을 남긴다. 만료된 뒤 다시 나간다
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            if (clock.instant().isAfter(event.leaseUntil())) {
                release(events.subList(i, events.size()), owner);
                break;
            }
            SendResult result = client.send(event.payload());
            switch (result.kind()) {
                case ACCEPTED -> {
                    if (record(store.markSent(event.id(), owner, clock.instant()), sent, event, result)) {
                        log.debug("결제 이벤트 전송: eventId={}, paymentId={}, result={}", event.eventId(),
                                event.paymentId(), result.detail());
                    }
                }
                case REJECTED -> {
                    if (record(store.park(event.id(), owner, result.detail()), parked, event, result)) {
                        log.warn("결제 이벤트 격리: eventId={}, paymentId={}, result={}", event.eventId(),
                                event.paymentId(), result.detail());
                    }
                }
                case UNAVAILABLE -> {
                    // 종료의 인터럽트로 끊긴 전송은 주문 서비스의 실패가 아니다
                    if (Thread.currentThread().isInterrupted()) {
                        return RunResult.UNAVAILABLE;
                    }
                    boolean recorded = record(store.reschedule(event.id(), owner, result.detail(),
                            clock.instant().plus(backoff(event.attemptCount() + 1))), retried, event, result);
                    // 나머지는 실패한 것이 아니므로 주문 서비스가 돌아오면 바로 나가게 둔다
                    release(events.subList(i + 1, events.size()), owner);
                    if (recorded) {
                        log.warn("결제 이벤트 전송 실패: eventId={}, paymentId={}, result={}", event.eventId(),
                                event.paymentId(), result.detail());
                    }
                    return RunResult.UNAVAILABLE;
                }
            }
        }
        return RunResult.MORE;
    }

    /** 행이 바뀐 결과만 센다. 선점을 잃었으면 새 선점자가 결과를 정하므로 무시했다고만 남긴다. */
    private boolean record(int updated, Counter counter, ClaimedEvent event, SendResult result) {
        if (updated == 0) {
            log.info("결제 이벤트 전송 결과 무시: eventId={}, paymentId={}, result={}", event.eventId(),
                    event.paymentId(), result.detail());
            return false;
        }
        counter.increment();
        return true;
    }

    private void release(List<ClaimedEvent> events, String owner) {
        store.release(events.stream().map(ClaimedEvent::id).toList(), owner);
    }

    /** @param failures 이번 실패까지의 전송 횟수 */
    private static Duration backoff(int failures) {
        return BACKOFF.get(Math.min(failures, BACKOFF.size()) - 1);
    }
}
