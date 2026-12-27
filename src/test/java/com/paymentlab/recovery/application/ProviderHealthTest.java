package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** 결제사 상태와 확인 시각(설계 5.2~5.4). Spring 컨텍스트 없이 확인한다. */
class ProviderHealthTest {

    private static final Duration INTERVAL = Duration.ofSeconds(30);
    private static final Instant T0 = Instant.parse("2026-12-16T01:00:00Z");

    private final ProviderHealth health = new ProviderHealth(INTERVAL);

    private static Instant at(long seconds) {
        return T0.plusSeconds(seconds);
    }

    @Test
    void startsSuspectAndProbesImmediately() {
        assertThat(health.suspect()).isTrue();
        assertThat(health.probeDue(T0)).isTrue();
        assertThat(health.pullCheckDue(T0)).isFalse();
        assertThat(health.aliveAt()).isNull();
    }

    @Test
    void noResponseThenAnswerTurnsAlive() {
        health.called(ProviderSignal.NO_RESPONSE, T0);
        assertThat(health.suspect()).isTrue();

        health.called(ProviderSignal.ANSWERED, at(1));
        assertThat(health.suspect()).isFalse();
        assertThat(health.aliveAt()).isEqualTo(at(1));

        health.called(ProviderSignal.NO_RESPONSE, at(2));
        assertThat(health.suspect()).isTrue();
        // 살아남을 확인한 시각은 의심으로 바뀌어도 남는다
        assertThat(health.aliveAt()).isEqualTo(at(1));
    }

    @Test
    void unclearChangesNothingButCountsAsCall() {
        health.called(ProviderSignal.UNCLEAR, T0);

        assertThat(health.suspect()).isTrue();
        assertThat(health.aliveAt()).isNull();
        assertThat(health.probeDue(at(29))).isFalse();
        assertThat(health.probeDue(at(30))).isTrue();

        health.called(ProviderSignal.ANSWERED, at(40));
        health.called(ProviderSignal.UNCLEAR, at(41));
        assertThat(health.suspect()).isFalse();
        assertThat(health.aliveAt()).isEqualTo(at(40));
    }

    @Test
    void notCalledChangesNothingAtAll() {
        health.called(ProviderSignal.NOT_CALLED, T0);
        assertThat(health.suspect()).isTrue();
        assertThat(health.probeDue(T0)).isTrue();

        health.called(ProviderSignal.NO_RESPONSE, T0);
        health.called(ProviderSignal.NOT_CALLED, at(29));
        assertThat(health.probeDue(at(30))).isTrue();
    }

    @Test
    void probeWaitsForIntervalSinceLastCall() {
        health.called(ProviderSignal.NO_RESPONSE, T0);

        assertThat(health.probeDue(T0.plusMillis(29_999))).isFalse();
        assertThat(health.probeDue(at(30))).isTrue();
    }

    @Test
    void pullCheckIsImmediateThenEveryInterval() {
        health.called(ProviderSignal.ANSWERED, T0);
        assertThat(health.probeDue(at(60))).isFalse();
        assertThat(health.pullCheckDue(T0)).isTrue();

        health.pullFinished(T0, 0, false, T0);

        assertThat(health.pullCheckDue(T0.plusMillis(29_999))).isFalse();
        assertThat(health.pullCheckDue(at(30))).isTrue();
    }

    @Test
    void circuitClosedTurnsAliveWithoutCall() {
        health.circuitClosed(T0);

        assertThat(health.suspect()).isFalse();
        assertThat(health.aliveAt()).isEqualTo(T0);
        assertThat(health.pullCheckDue(T0)).isTrue();
        // 호출한 것이 아니므로 의심으로 바뀌면 바로 정찰할 수 있다
        health.pullFinished(T0, 0, true, T0);
        assertThat(health.probeDue(T0)).isTrue();
    }

    @Test
    void aliveAtNeverGoesBackwards() {
        health.circuitClosed(at(5));
        health.called(ProviderSignal.NO_RESPONSE, at(6));

        health.called(ProviderSignal.ANSWERED, at(3));

        assertThat(health.suspect()).isFalse();
        assertThat(health.aliveAt()).isEqualTo(at(5));
    }

    @Test
    void newerFailureTurnsSuspect() {
        health.called(ProviderSignal.ANSWERED, T0);

        health.pullFinished(T0, 0, true, at(1));

        assertThat(health.suspect()).isTrue();
        assertThat(health.pullCheckDue(at(60))).isFalse();
    }

    @Test
    void recoverySignalDuringPullIsNotOverwritten() {
        health.called(ProviderSignal.ANSWERED, T0);
        health.circuitClosed(at(2));

        health.pullFinished(T0, 0, true, at(3));

        assertThat(health.suspect()).isFalse();
        assertThat(health.pullCheckDue(at(3))).isTrue();

        ProviderHealth pulled = new ProviderHealth(INTERVAL);
        pulled.called(ProviderSignal.ANSWERED, T0);
        pulled.circuitClosed(at(2));

        pulled.pullFinished(T0, 1, true, at(3));

        assertThat(pulled.suspect()).isFalse();
        assertThat(pulled.pullCheckDue(at(32))).isFalse();
        assertThat(pulled.pullCheckDue(at(33))).isTrue();
    }
}
