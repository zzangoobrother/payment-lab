package com.paymentlab.ops.metrics;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 묶음을 주기별로 갱신하고 마지막 성공 시각을 남긴다(설계 5.7). 한 묶음의 실패는 다른 묶음을 막지 않는다.
 * 실패한 묶음은 마지막 값을 그대로 두므로, 값이 멈춘 것은 마지막 성공 시각으로 안다.
 */
@Component
class MetricsSnapshotRefresher {

    private static final Logger log = LoggerFactory.getLogger(MetricsSnapshotRefresher.class);

    private final List<SnapshotGroup> groups;
    private final Clock clock;
    /** 묶음 이름별 마지막 성공 시각(epoch 밀리초). 성공한 적이 없으면 0이다. */
    private final Map<String, AtomicLong> lastSuccess;

    MetricsSnapshotRefresher(List<SnapshotGroup> groups, MeterRegistry registry, Clock clock) {
        this.groups = List.copyOf(groups);
        this.clock = clock;
        this.lastSuccess = groups.stream()
                .map(SnapshotGroup::name)
                .collect(Collectors.toUnmodifiableMap(Function.identity(), name -> new AtomicLong()));
        lastSuccess.forEach((name, millis) -> Gauge
                .builder("payment.metrics.snapshot.last.success", millis, value -> value.get() / 1000.0)
                .description("집계가 마지막으로 성공한 시각(epoch 초)")
                .tag("group", name)
                .baseUnit("seconds")
                .register(registry));
    }

    void refresh(Cadence cadence) {
        for (SnapshotGroup group : groups) {
            if (group.cadence() != cadence) {
                continue;
            }
            Instant now = clock.instant();
            try {
                group.refresh(now);
                lastSuccess.get(group.name()).set(now.toEpochMilli());
            } catch (Throwable e) {
                // Error까지 잡는다. 빠져나가면 같은 주기의 뒤 묶음이 갱신되지 않는다
                log.warn("지표 집계 실패: group={}, exception={}", group.name(), e.getClass().getName());
            }
        }
    }
}
