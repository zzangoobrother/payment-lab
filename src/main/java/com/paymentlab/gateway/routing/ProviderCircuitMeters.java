package com.paymentlab.gateway.routing;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 결제사별 회로 상태·전이 횟수와 Bulkhead 남은 자리를 지표로 낸다(설계 5.5). */
@Component
public class ProviderCircuitMeters implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(ProviderCircuitMeters.class);

    private final ProviderCircuits circuits;

    ProviderCircuitMeters(ProviderCircuits circuits) {
        this.circuits = circuits;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (String provider : circuits.providers()) {
            bindCircuit(registry, provider, circuits.circuitBreaker(provider));
            Gauge.builder("payment.gateway.bulkhead.available", circuits.bulkhead(provider),
                            (Bulkhead bulkhead) -> bulkhead.getMetrics().getAvailableConcurrentCalls())
                    .tags("provider", provider)
                    .register(registry);
            // 상한이 없으면(매장 몫 0) 온라인이 쓸 수 있는 자리는 전체의 남은 자리와 같다
            Gauge.builder("payment.gateway.bulkhead.online.available",
                            circuits.onlineLimit(provider).orElseGet(() -> circuits.bulkhead(provider)),
                            (Bulkhead bulkhead) -> bulkhead.getMetrics().getAvailableConcurrentCalls())
                    .tags("provider", provider)
                    .register(registry);
        }
    }

    private void bindCircuit(MeterRegistry registry, String provider, CircuitBreaker circuitBreaker) {
        // 첫 전이를 increase가 놓치지 않게 모든 상태의 카운터를 0으로 만들어 둔다
        Map<CircuitBreaker.State, Counter> transitions = new EnumMap<>(CircuitBreaker.State.class);
        for (CircuitBreaker.State state : CircuitBreaker.State.values()) {
            Gauge.builder("payment.gateway.circuit.state", circuitBreaker,
                            circuit -> circuit.getState() == state ? 1 : 0)
                    .tags("provider", provider, "state", state.name())
                    .register(registry);
            transitions.put(state, Counter.builder("payment.gateway.circuit.transitions")
                    .tags("provider", provider, "to", state.name())
                    .register(registry));
        }
        // 리스너의 예외는 resilience4j가 잡아 호출 스레드로 전파되지 않는다. 그래도 여기서 잡는 것은
        // 라이브러리가 예외 메시지와 스택을 로그에 남기지 않게 하기 위해서다
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            try {
                transitions.get(event.getStateTransition().getToState()).increment();
            } catch (RuntimeException e) {
                log.warn("회로 전이 지표 기록 실패 exception={}", e.getClass().getName());
            }
        });
    }
}
