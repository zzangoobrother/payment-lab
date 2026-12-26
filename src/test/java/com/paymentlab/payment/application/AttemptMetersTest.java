package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Phase;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.MeterProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 시도 지표의 태그 조합, 음수 시간, 히스토그램 경계. */
class AttemptMetersTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AttemptMeters meters = new AttemptMeters(registry, Set.of("A", "B"));

    @Test
    void registersEveryValidCombinationAtZero() {
        List<String> authorize = List.of("INITIAL/APPROVED/NONE", "INITIAL/DECLINED/NONE", "INITIAL/UNKNOWN/NONE",
                "INITIAL/NOT_SENT/CONNECT_FAILED", "INITIAL/NOT_SENT/CIRCUIT_OPEN", "INITIAL/NOT_SENT/BULKHEAD_FULL",
                "RECOVERY/APPROVED/NONE", "RECOVERY/DECLINED/NONE", "RECOVERY/NOT_SENT/CONFIRMED_NOT_PROCESSED");
        List<String> cancel = List.of("INITIAL/APPROVED/NONE", "INITIAL/DECLINED/NONE", "INITIAL/UNKNOWN/NONE",
                "RECOVERY/APPROVED/NONE", "RECOVERY/DECLINED/NONE", "RECOVERY/NOT_SENT/CONFIRMED_NOT_PROCESSED");
        List<String> expected = new ArrayList<>();
        for (String provider : List.of("A", "B")) {
            for (String channel : List.of("ONLINE", "POS")) {
                authorize.forEach(tail -> expected.add(provider + "/" + channel + "/AUTHORIZE/" + tail));
                for (String operation : List.of("CANCEL", "COMPENSATION_CANCEL")) {
                    cancel.forEach(tail -> expected.add(provider + "/" + channel + "/" + operation + "/" + tail));
                }
            }
        }

        var counters = registry.find("payment.attempt.results").counters();

        assertThat(expected).hasSize(84);
        assertThat(counters).extracting(AttemptMetersTest::key).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(counters).allSatisfy(counter -> assertThat(counter.count()).isZero());
    }

    @Test
    void registersTimersAtZero() {
        List<String> recovery = new ArrayList<>();
        List<String> call = new ArrayList<>();
        for (String provider : List.of("A", "B")) {
            for (String operation : List.of("AUTHORIZE", "CANCEL", "COMPENSATION_CANCEL")) {
                recovery.add(provider + "/" + operation);
            }
            for (String channel : List.of("ONLINE", "POS")) {
                call.add(provider + "/" + channel + "/AUTHORIZE");
                call.add(provider + "/" + channel + "/CANCEL");
            }
        }
        assertThat(recovery).hasSize(6);
        assertThat(call).hasSize(8);

        var recoveryTimers = registry.find("payment.recovery.duration").timers();
        var callTimers = registry.find("payment.attempt.call").timers();

        assertThat(recoveryTimers).extracting(timer -> key(timer, "provider", "operation"))
                .containsExactlyInAnyOrderElementsOf(recovery);
        assertThat(callTimers).extracting(timer -> key(timer, "provider", "channel", "operation"))
                .containsExactlyInAnyOrderElementsOf(call);
        assertThat(recoveryTimers).allSatisfy(timer -> assertThat(timer.count()).isZero());
        assertThat(callTimers).allSatisfy(timer -> assertThat(timer.count()).isZero());
    }

    private static String key(Meter meter, String... tags) {
        return String.join("/", Arrays.stream(tags).map(tag -> meter.getId().getTag(tag)).toList());
    }

    private static String key(Counter counter) {
        return key(counter, "provider", "channel", "operation", "phase", "result", "reason");
    }

    @Test
    void countsUnlistedProvider() {
        meters.countResult("C", Channel.ONLINE, Operation.AUTHORIZE, Phase.RECOVERY, Result.APPROVED, null);

        assertThat(MeterProbe.count(registry, "payment.attempt.results", "provider", "C")).isEqualTo(1);
    }

    @Test
    void negativeRecoveryIsRecordedAsZero() {
        meters.recordRecovery("A", Operation.AUTHORIZE, Duration.ofSeconds(-3));

        assertThat(MeterProbe.timerCount(registry, "payment.recovery.duration", "provider", "A")).isEqualTo(1);
        assertThat(MeterProbe.totalSeconds(registry, "payment.recovery.duration", "provider", "A")).isZero();
    }

    @Test
    void recoveryBoundaries() {
        meters.recordRecovery("A", Operation.AUTHORIZE, Duration.ofSeconds(1));

        CountAtBucket[] buckets = registry.find("payment.recovery.duration").timer().takeSnapshot()
                .histogramCounts();

        assertThat(buckets).extracting(bucket -> bucket.bucket(TimeUnit.SECONDS))
                .containsExactly(10.0, 30.0, 60.0, 300.0, 600.0, 1800.0, 3600.0);
    }
}
