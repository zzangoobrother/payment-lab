package com.paymentlab.gateway.routing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 결제사별 Circuit Breaker·Bulkhead 설정(payment.gateway.resilience.*). 기본값은 설계 5.5의 가상값이다.
 *
 * @param slidingWindowSize 호출 수 기준 슬라이딩 윈도 크기
 * @param minimumNumberOfCalls 장애율을 계산하기 시작하는 최소 호출 수
 * @param failureRateThreshold 장애율 임계(%)
 * @param waitDurationInOpenState OPEN 유지 시간(지나면 트래픽 없이 HALF_OPEN으로 자동 전이)
 * @param permittedNumberOfCallsInHalfOpenState HALF_OPEN에서 허용하는 호출 수
 * @param bulkheadMaxConcurrentCalls 결제사별 동시 승인 호출 수(대기 없음)
 */
@ConfigurationProperties("payment.gateway.resilience")
public record ResilienceProperties(
        @DefaultValue("20") int slidingWindowSize,
        @DefaultValue("10") int minimumNumberOfCalls,
        @DefaultValue("50") int failureRateThreshold,
        @DefaultValue("30s") Duration waitDurationInOpenState,
        @DefaultValue("3") int permittedNumberOfCallsInHalfOpenState,
        @DefaultValue("20") int bulkheadMaxConcurrentCalls) {

    public ResilienceProperties {
        requirePositive(slidingWindowSize, "sliding-window-size");
        requirePositive(minimumNumberOfCalls, "minimum-number-of-calls");
        requirePositive(permittedNumberOfCallsInHalfOpenState, "permitted-number-of-calls-in-half-open-state");
        if (failureRateThreshold < 1 || failureRateThreshold > 100) {
            throw new IllegalArgumentException("payment.gateway.resilience.failure-rate-threshold: 1~100이어야 합니다");
        }
        if (waitDurationInOpenState.isZero() || waitDurationInOpenState.isNegative()) {
            throw new IllegalArgumentException("payment.gateway.resilience.wait-duration-in-open-state: 양수여야 합니다");
        }
        if (bulkheadMaxConcurrentCalls < 0) {
            throw new IllegalArgumentException("payment.gateway.resilience.bulkhead-max-concurrent-calls: 0 이상이어야 합니다");
        }
    }

    private static void requirePositive(int value, String name) {
        if (value < 1) {
            throw new IllegalArgumentException("payment.gateway.resilience." + name + ": 1 이상이어야 합니다");
        }
    }
}
