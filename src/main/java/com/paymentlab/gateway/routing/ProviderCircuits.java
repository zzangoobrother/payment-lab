package com.paymentlab.gateway.routing;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 결제사마다 Circuit Breaker 하나와 Bulkhead 하나를 들고 있다. 인스턴스 이름은 결제사 이름이다.
 * 매장 몫이 있으면 온라인 승인에만 거는 상한 Bulkhead를 하나 더 둔다(얻는 순서는 ResilientPaymentGateway 설명 참고).
 * OPEN은 트래픽 없이도 OPEN 유지 시간 뒤 HALF_OPEN으로 자동 전이한다(라우터·취소가 회로 상태만 읽기 때문).
 */
public class ProviderCircuits {

    private static final Logger log = LoggerFactory.getLogger(ProviderCircuits.class);

    private final Map<String, CircuitBreaker> circuitBreakers = new TreeMap<>();
    private final Map<String, Bulkhead> bulkheads = new TreeMap<>();
    private final Map<String, Bulkhead> onlineLimits = new TreeMap<>();

    public ProviderCircuits(Collection<String> providers, ResilienceProperties properties) {
        CircuitBreakerConfig circuitConfig = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.slidingWindowSize())
                .minimumNumberOfCalls(properties.minimumNumberOfCalls())
                .failureRateThreshold(properties.failureRateThreshold())
                .waitDurationInOpenState(properties.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(properties.permittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // 회로는 결과(장애율)로만 열린다. 느린 호출 조건이 기본값이면 성공만으로도 열릴 수 있어
                // 사실상 도달하지 않는 임계로 끈다(설정으로 노출하지 않는다)
                .slowCallRateThreshold(100)
                .slowCallDurationThreshold(Duration.ofHours(1))
                .build();
        BulkheadConfig bulkheadConfig = BulkheadConfig.custom()
                .maxConcurrentCalls(properties.bulkheadMaxConcurrentCalls())
                .maxWaitDuration(Duration.ZERO)
                .build();
        // 매장 몫이 0이면 상한을 만들지 않는다. 같은 크기를 겹쳐 두면 두 허가 사이에 없던 거절이 생길 수 있다
        BulkheadConfig onlineConfig = properties.posReservedConcurrentCalls() == 0 ? null : BulkheadConfig.custom()
                .maxConcurrentCalls(properties.bulkheadMaxConcurrentCalls() - properties.posReservedConcurrentCalls())
                .maxWaitDuration(Duration.ZERO)
                .build();
        for (String provider : providers) {
            CircuitBreaker circuitBreaker = CircuitBreaker.of(provider, circuitConfig);
            // 값(URL 등)은 남기지 않고 결제사 이름과 상태만 남긴다
            circuitBreaker.getEventPublisher().onStateTransition(event -> log.warn("회로 상태 전이 provider={} from={} to={}",
                    provider, event.getStateTransition().getFromState(), event.getStateTransition().getToState()));
            circuitBreakers.put(provider, circuitBreaker);
            bulkheads.put(provider, Bulkhead.of(provider, bulkheadConfig));
            if (onlineConfig != null) {
                onlineLimits.put(provider, Bulkhead.of(provider, onlineConfig));
            }
        }
    }

    /** 설정된 결제사 이름. 이름순이다. */
    public Set<String> providers() {
        return Collections.unmodifiableSet(circuitBreakers.keySet());
    }

    /** 결제사가 설정에 있어 회로가 만들어졌는지. 설정에서 빠진 결제사는 다른 결제사로 대체하지 않는다. */
    public boolean isConfigured(String provider) {
        return circuitBreakers.containsKey(provider);
    }

    /** 승인 후보에서 뺄 상태인지(OPEN 또는 FORCED_OPEN). HALF_OPEN은 후보로 남는다. */
    public boolean isOpen(String provider) {
        CircuitBreaker.State state = circuitBreaker(provider).getState();
        return state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN;
    }

    public CircuitBreaker circuitBreaker(String provider) {
        CircuitBreaker circuitBreaker = circuitBreakers.get(provider);
        if (circuitBreaker == null) {
            throw new IllegalStateException("결제사 회로가 설정되지 않았습니다: " + provider);
        }
        return circuitBreaker;
    }

    public Bulkhead bulkhead(String provider) {
        Bulkhead bulkhead = bulkheads.get(provider);
        if (bulkhead == null) {
            throw new IllegalStateException("결제사 Bulkhead가 설정되지 않았습니다: " + provider);
        }
        return bulkhead;
    }

    /** 온라인 승인에만 거는 상한. 매장 몫이 0이면 없다. */
    public Optional<Bulkhead> onlineLimit(String provider) {
        // 설정에 없는 결제사를 "상한 없음"으로 답하지 않는다
        bulkhead(provider);
        return Optional.ofNullable(onlineLimits.get(provider));
    }

    /**
     * 모든 회로를 CLOSED·빈 집계로 되돌린다(테스트용). FORCED_OPEN도 풀린다.
     * Bulkhead는 초기화 대상이 아니다. 자리는 호출이 끝날 때 반납된다.
     */
    public void resetAll() {
        circuitBreakers.values().forEach(CircuitBreaker::reset);
    }
}
