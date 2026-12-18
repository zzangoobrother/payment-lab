package com.paymentlab.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/** 테스트에서 시각을 직접 옮길 수 있는 시계. 여러 스레드에서 읽어도 안전하다. */
public class MutableClock extends Clock {

    private final AtomicReference<Instant> now;

    public MutableClock(Instant initial) {
        this.now = new AtomicReference<>(initial);
    }

    public void set(Instant instant) {
        now.set(instant);
    }

    public void advance(Duration duration) {
        now.updateAndGet(current -> current.plus(duration));
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        // 항상 UTC로만 쓰므로 존 변경은 지원하지 않고 자기 자신을 돌려준다
        return this;
    }

    @Override
    public Instant instant() {
        return now.get();
    }
}
