package com.paymentlab.recovery.application;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/** 결제사 하나의 상태. 회로 이벤트가 다른 스레드에서 오므로 모든 메서드는 synchronized다. 처음은 의심이다. */
public class ProviderHealth {

    private final Duration interval;
    private boolean suspect = true;
    private Instant aliveAt;
    private Instant calledAt;
    private Instant pullCheckedAt;

    public ProviderHealth(Duration interval) {
        this.interval = Objects.requireNonNull(interval, "interval이 필요합니다");
    }

    /** 조회나 전송 한 번이 끝났다. NOT_CALLED면 아무것도 바꾸지 않는다. */
    public synchronized void called(ProviderSignal signal, Instant now) {
        if (signal == ProviderSignal.NOT_CALLED) {
            return;
        }
        calledAt = now;
        if (signal == ProviderSignal.ANSWERED) {
            alive(now);
        } else if (signal == ProviderSignal.NO_RESPONSE) {
            suspect = true;
        }
    }

    /** 회로가 닫혔다. 호출한 것은 아니므로 호출 시각은 남기지 않는다. */
    public synchronized void circuitClosed(Instant now) {
        alive(now);
    }

    public synchronized boolean suspect() {
        return suspect;
    }

    /** 의심이고, 호출한 적이 없거나 마지막 호출에서 간격이 지났다. */
    public synchronized boolean probeDue(Instant now) {
        return suspect && elapsed(calledAt, now);
    }

    /** 살아남이고, 당기기를 확인한 적이 없거나 마지막 확인에서 간격이 지났다. */
    public synchronized boolean pullCheckDue(Instant now) {
        return !suspect && elapsed(pullCheckedAt, now);
    }

    /** 마지막으로 살아남을 확인한 시각. 없으면 null. */
    public synchronized Instant aliveAt() {
        return aliveAt;
    }

    /**
     * 당기기 확인이 끝났다. usedAliveAt은 확인을 시작할 때 읽은 aliveAt이다.
     * 그 사이 새 회복 신호가 없었고 newerFailure면 의심으로 바꾼다. 새 신호가 있었으면 의심으로 바꾸지 않고,
     * 당긴 것도 없었으면 확인한 것으로 치지 않아 다음 바퀴에 새 시각으로 다시 확인한다.
     */
    public synchronized void pullFinished(Instant usedAliveAt, int pulled, boolean newerFailure, Instant now) {
        boolean signaled = !Objects.equals(usedAliveAt, aliveAt);
        if (signaled && pulled == 0) {
            return;
        }
        if (!signaled && newerFailure) {
            suspect = true;
        }
        pullCheckedAt = now;
    }

    private void alive(Instant now) {
        suspect = false;
        // 다른 스레드의 신호가 늦게 도착해도 뒤로 가지 않는다
        if (aliveAt == null || now.isAfter(aliveAt)) {
            aliveAt = now;
        }
    }

    private boolean elapsed(Instant since, Instant now) {
        return since == null || !since.plus(interval).isAfter(now);
    }
}
