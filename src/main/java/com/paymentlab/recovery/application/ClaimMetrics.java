package com.paymentlab.recovery.application;

import com.paymentlab.gateway.routing.ProviderCircuits;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 선점 실패 지표(설계 5.1). 선점 트랜잭션은 롤백돼 DB에 흔적이 없으므로 작업자가 직접 기록한다.
 * 한쪽의 성공이 다른 쪽의 실패를 지우지 않도록 결제사(provider 라벨)마다 센다.
 * 지표의 예외는 여기서 잡아 복구 작업자로 내보내지 않는다.
 */
@Component
public class ClaimMetrics {

    private static final Logger log = LoggerFactory.getLogger(ClaimMetrics.class);

    private final MeterRegistry registry;
    private final Map<String, Series> series = new ConcurrentHashMap<>();

    public ClaimMetrics(MeterRegistry registry, ProviderCircuits circuits) {
        this.registry = registry;
        // 설정된 결제사의 시계열은 실패가 나기 전에도 0으로 보이게 한다. 결제사를 가리지 않는 실행의 것은
        // 운영에서 늘 0인 가짜 결제사로 보이므로 처음 쓸 때 등록한다
        circuits.providers().forEach(this::seriesOf);
    }

    /** 선점이 예외로 끝났다. */
    public void failed(String provider) {
        try {
            Series target = seriesOf(provider);
            target.consecutive().incrementAndGet();
            target.failures().increment();
        } catch (RuntimeException e) {
            log.warn("선점 지표 기록 실패: exception={}", e.getClass().getName());
        }
    }

    /** 선점이 예외 없이 끝났다(가져올 작업이 없는 경우 포함). */
    public void succeeded(String provider) {
        try {
            seriesOf(provider).consecutive().set(0);
        } catch (RuntimeException e) {
            // 선점은 이미 커밋됐다. 여기서 예외가 나가면 선점한 작업이 lease가 끝날 때까지 버려진다
            log.warn("선점 지표 기록 실패: exception={}", e.getClass().getName());
        }
    }

    private Series seriesOf(String provider) {
        return series.computeIfAbsent(provider, this::register);
    }

    private Series register(String provider) {
        AtomicInteger consecutive = new AtomicInteger();
        Counter failures = Counter.builder("payment.recovery.claim.failures")
                .description("복구 작업 선점 실패 누계")
                .tag("provider", provider)
                .register(registry);
        Gauge.builder("payment.recovery.claim.consecutive.failures", consecutive, AtomicInteger::get)
                .description("연속으로 실패한 복구 작업 선점 수")
                .tag("provider", provider)
                .register(registry);
        return new Series(failures, consecutive);
    }

    private record Series(Counter failures, AtomicInteger consecutive) {
    }
}
