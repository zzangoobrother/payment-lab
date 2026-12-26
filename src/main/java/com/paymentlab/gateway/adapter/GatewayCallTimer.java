package com.paymentlab.gateway.adapter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 결제사 호출 한 번의 시간과 결과를 {@code payment.gateway.calls}에 남긴다(설계 5.4).
 * 지표 기록의 실패는 호출 결과로 내보내지 않는다.
 */
final class GatewayCallTimer {

    private static final String CALLS = "payment.gateway.calls";
    private static final Outcome EXCEPTION = Outcome.of("EXCEPTION");
    private static final Logger log = LoggerFactory.getLogger(GatewayCallTimer.class);

    private final MeterRegistry registry;

    GatewayCallTimer(MeterRegistry registry) {
        this.registry = registry;
    }

    /** call을 실행하고 시간과 결과를 남긴다. 예외면 outcome=EXCEPTION, reason=NONE으로 남기고 다시 던진다. */
    <R> R time(String provider, String operation, Supplier<R> call, Function<R, Outcome> classify) {
        long start = System.nanoTime();
        R result;
        try {
            result = call.get();
        } catch (Throwable e) {
            record(provider, operation, start, () -> EXCEPTION);
            throw e;
        }
        record(provider, operation, start, () -> classify.apply(result));
        return result;
    }

    private void record(String provider, String operation, long start, Supplier<Outcome> outcome) {
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
        try {
            Outcome tags = outcome.get();
            Timer.builder(CALLS)
                    .tags("provider", provider, "operation", operation,
                            "outcome", tags.outcome(), "reason", tags.reason())
                    .register(registry)
                    .record(elapsed);
        } catch (RuntimeException e) {
            log.warn("결제사 호출 지표 기록 실패 exception={}", e.getClass().getSimpleName());
        }
    }

    /** 타이머의 outcome·reason 태그. reason에는 어댑터가 정한 상수만 넣는다(결제사가 보낸 코드 금지). */
    record Outcome(String outcome, String reason) {

        /** 사유 코드가 없는 결과. reason은 NONE이다. */
        static Outcome of(String outcome) {
            return new Outcome(outcome, "NONE");
        }
    }
}
