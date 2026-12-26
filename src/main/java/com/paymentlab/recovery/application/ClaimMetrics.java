package com.paymentlab.recovery.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 선점 실패 지표(설계 5.7). 선점 트랜잭션은 롤백돼 DB에 흔적이 없으므로 작업자가 직접 기록한다.
 * 지표의 예외는 여기서 잡아 복구 작업자로 내보내지 않는다.
 */
@Component
public class ClaimMetrics {

    private static final Logger log = LoggerFactory.getLogger(ClaimMetrics.class);

    private final Counter failures;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    public ClaimMetrics(MeterRegistry registry) {
        this.failures = Counter.builder("payment.recovery.claim.failures")
                .description("복구 작업 선점 실패 누계")
                .register(registry);
        Gauge.builder("payment.recovery.claim.consecutive.failures", consecutiveFailures, AtomicInteger::get)
                .description("연속으로 실패한 복구 작업 선점 수")
                .register(registry);
    }

    /** 선점이 예외로 끝났다. */
    public void failed() {
        consecutiveFailures.incrementAndGet();
        try {
            failures.increment();
        } catch (RuntimeException e) {
            log.warn("선점 지표 기록 실패: exception={}", e.getClass().getName());
        }
    }

    /** 선점이 예외 없이 끝났다(가져올 작업이 없는 경우 포함). */
    public void succeeded() {
        consecutiveFailures.set(0);
    }
}
