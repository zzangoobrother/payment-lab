package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.ref.Reference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MetricsSnapshotRefresherTest {

    private static final String LAST_SUCCESS = "payment.metrics.snapshot.last.success";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MutableClock clock = new MutableClock(START);
    private final List<String> refreshed = new ArrayList<>();

    private final class FakeGroup implements SnapshotGroup {
        private final String name;
        private final Cadence cadence;
        private boolean failing;
        private Error error;

        private FakeGroup(String name, Cadence cadence) {
            this.name = name;
            this.cadence = cadence;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Cadence cadence() {
            return cadence;
        }

        @Override
        public void refresh(Instant now) {
            if (failing) {
                throw new IllegalStateException("집계 실패");
            }
            if (error != null) {
                throw error;
            }
            refreshed.add(name);
        }
    }

    private double lastSuccess(String group) {
        return MeterProbe.gauge(registry, LAST_SUCCESS, "group", group).orElseThrow();
    }

    @Test
    void failingGroupDoesNotStopOthers() {
        FakeGroup first = new FakeGroup("first", Cadence.FAST);
        FakeGroup middle = new FakeGroup("middle", Cadence.FAST);
        FakeGroup last = new FakeGroup("last", Cadence.FAST);
        var refresher = new MetricsSnapshotRefresher(List.of(first, middle, last), registry, clock);
        refresher.refresh(Cadence.FAST);
        refreshed.clear();

        clock.advance(Duration.ofSeconds(15));
        middle.failing = true;
        refresher.refresh(Cadence.FAST);

        assertThat(refreshed).containsExactly("first", "last");
        double now = clock.instant().getEpochSecond();
        assertThat(lastSuccess("first")).isEqualTo(now);
        assertThat(lastSuccess("last")).isEqualTo(now);
        assertThat(lastSuccess("middle")).isEqualTo(START.getEpochSecond());
        Reference.reachabilityFence(refresher);
    }

    @Test
    void errorInOneGroupDoesNotStopOthers() {
        FakeGroup first = new FakeGroup("first", Cadence.FAST);
        FakeGroup last = new FakeGroup("last", Cadence.FAST);
        first.error = new AssertionError("집계 오류");
        var refresher = new MetricsSnapshotRefresher(List.of(first, last), registry, clock);

        refresher.refresh(Cadence.FAST);

        assertThat(refreshed).containsExactly("last");
        assertThat(lastSuccess("first")).isZero();
        assertThat(lastSuccess("last")).isEqualTo(START.getEpochSecond());
        Reference.reachabilityFence(refresher);
    }

    @Test
    void lastSuccessStartsAtZero() {
        // 게이지는 값을 약하게 참조하므로 단언하는 동안 refresher를 붙들어 둔다
        var refresher = new MetricsSnapshotRefresher(List.of(new FakeGroup("a", Cadence.FAST), new FakeGroup("b", Cadence.SLOW)),
                registry, clock);

        assertThat(lastSuccess("a")).isZero();
        assertThat(lastSuccess("b")).isZero();
        Reference.reachabilityFence(refresher);
    }

    @Test
    void refreshRunsOnlyRequestedCadence() {
        var refresher = new MetricsSnapshotRefresher(
                List.of(new FakeGroup("fast", Cadence.FAST), new FakeGroup("slow", Cadence.SLOW)), registry, clock);

        refresher.refresh(Cadence.FAST);

        assertThat(refreshed).containsExactly("fast");
        assertThat(lastSuccess("slow")).isZero();
        Reference.reachabilityFence(refresher);
    }
}
