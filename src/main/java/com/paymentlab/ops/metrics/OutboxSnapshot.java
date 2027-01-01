package com.paymentlab.ops.metrics;

import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.outbox.infrastructure.OutboxStore.Backlog;
import com.paymentlab.outbox.worker.OutboxConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * 결제 이벤트의 적체(Phase 6c 설계 5.8). 읽기만 하고 잠그지 않는다.
 * 주문 서비스 주소가 없으면 안 보내는 것이 정상이므로 등록하지 않는다.
 */
@Component
@Conditional(OutboxConfig.OrderServiceConfigured.class)
public class OutboxSnapshot implements SnapshotGroup {

    private final SnapshotJdbc jdbc;
    private final OutboxStore store;
    private final MultiGauge events;
    private final MultiGauge oldestPendingAge;

    public OutboxSnapshot(SnapshotJdbc jdbc, OutboxStore store, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.store = store;
        this.events = MultiGauge.builder("payment.outbox.events")
                .description("상태별 결제 이벤트 수(PENDING, PARKED)")
                .register(registry);
        this.oldestPendingAge = MultiGauge.builder("payment.outbox.oldest.pending.age")
                .description("가장 오래된 PENDING 결제 이벤트의 나이")
                .baseUnit("seconds")
                .register(registry);
    }

    @Override
    public String name() {
        return "outbox";
    }

    @Override
    public Cadence cadence() {
        return Cadence.FAST;
    }

    @Override
    public void refresh(Instant now) {
        Backlog backlog = store.backlog(jdbc.template());
        events.register(List.of(
                MultiGauge.Row.of(Tags.of("state", "PENDING"), backlog.pending()),
                MultiGauge.Row.of(Tags.of("state", "PARKED"), backlog.parked())), true);
        SnapshotJdbc.set(oldestPendingAge, SnapshotJdbc.ageSeconds(backlog.oldestPendingAt(), now));
    }
}
