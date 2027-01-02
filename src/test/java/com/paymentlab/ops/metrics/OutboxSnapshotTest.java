package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import com.paymentlab.outbox.OutboxScenarios;
import com.paymentlab.support.MeterProbe;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/** 결제 이벤트 적체 집계(Phase 6c 설계 5.8). 묶음은 테스트마다 새 레지스트리로 직접 만든다. */
class OutboxSnapshotTest extends OutboxScenarios {

    private static final String EVENTS = "payment.outbox.events";
    private static final String AGE = "payment.outbox.oldest.pending.age";

    @Autowired
    private DataSource dataSource;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private MeterRegistry applicationRegistry;

    private SimpleMeterRegistry registry;
    private OutboxSnapshot snapshot;

    @BeforeEach
    void createSnapshot() {
        registry = new SimpleMeterRegistry();
        snapshot = new OutboxSnapshot(new SnapshotJdbc(dataSource),
                context.getBean(com.paymentlab.outbox.infrastructure.OutboxStore.class), registry);
    }

    private double events(String state) {
        return MeterProbe.gauge(registry, EVENTS, "state", state).orElseThrow();
    }

    private double age() {
        return MeterProbe.gauge(registry, AGE).orElseThrow();
    }

    private void setState(long id, String state) {
        jdbcTemplate.update("UPDATE outbox_event SET state = ?, sent_at = ? WHERE id = ?", state,
                state.equals("SENT") ? utc(testTime.now()) : null, id);
    }

    @Test
    void emptyTableReportsZeros() {
        snapshot.refresh(testTime.now());

        assertThat(events("PENDING")).isZero();
        assertThat(events("PARKED")).isZero();
        assertThat(age()).isZero();
        assertThat(snapshot.name()).isEqualTo("outbox");
        assertThat(snapshot.cadence()).isEqualTo(Cadence.FAST);
    }

    /** 나이는 PENDING의 created_at만 본다. 더 오래된 SENT와 PARKED는 넣지 않는다. */
    @Test
    void countsByStateAndAgeOfOldestPending() {
        setState(insertPaidEvent(1), "SENT");
        setState(insertPaidEvent(2), "PARKED");
        testTime.advance(Duration.ofSeconds(100));
        insertPaidEvent(3);
        testTime.advance(Duration.ofSeconds(60));
        insertPaidEvent(4);
        insertPaidEvent(5);
        testTime.advance(Duration.ofSeconds(30));

        snapshot.refresh(testTime.now());

        assertThat(events("PENDING")).isEqualTo(3);
        assertThat(events("PARKED")).isEqualTo(1);
        assertThat(age()).isEqualTo(90);

        jdbcTemplate.update("UPDATE outbox_event SET state = 'SENT', sent_at = ? WHERE state = 'PENDING'",
                utc(testTime.now()));
        snapshot.refresh(testTime.now());

        assertThat(events("PENDING")).isZero();
        assertThat(age()).isZero();
    }

    /** 이 컨텍스트에는 주문 서비스 주소가 없다. 안 보내는 것이 정상이므로 지표를 내지 않는다. */
    @Test
    void notRegisteredWithoutOrderServiceAddress() {
        assertThat(context.getBeanNamesForType(OutboxSnapshot.class)).isEmpty();
        assertThat(applicationRegistry.find(EVENTS).meters()).isEmpty();
        assertThat(applicationRegistry.find(AGE).meters()).isEmpty();
    }
}
