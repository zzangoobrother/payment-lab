package com.paymentlab.support;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;

/** 테스트에서 지표 값을 읽는 도우미. 태그는 키와 값을 번갈아 준다. */
public final class MeterProbe {

    private MeterProbe() {
    }

    /** 맞는 카운터의 합. 없으면 0. */
    public static double count(MeterRegistry registry, String name, String... tags) {
        return registry.find(name).tags(tags).counters().stream().mapToDouble(Counter::count).sum();
    }

    /** 맞는 타이머의 건수 합. 없으면 0. */
    public static long timerCount(MeterRegistry registry, String name, String... tags) {
        return registry.find(name).tags(tags).timers().stream().mapToLong(Timer::count).sum();
    }

    /** 맞는 타이머의 누적 시간(초) 합. 없으면 0. */
    public static double totalSeconds(MeterRegistry registry, String name, String... tags) {
        return registry.find(name).tags(tags).timers().stream()
                .mapToDouble(timer -> timer.totalTime(TimeUnit.SECONDS)).sum();
    }

    /** 맞는 게이지의 값. 없으면 빈 값. */
    public static OptionalDouble gauge(MeterRegistry registry, String name, String... tags) {
        Gauge gauge = registry.find(name).tags(tags).gauge();
        return gauge == null ? OptionalDouble.empty() : OptionalDouble.of(gauge.value());
    }
}
