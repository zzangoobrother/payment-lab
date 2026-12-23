package com.paymentlab.payment.application;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 보상 취소 시도 정책(payment.compensation.*, 설계 5.7).
 *
 * @param maxAttempts 원승인 하나에 만들 수 있는 보상 취소 시도 수. 지연이 정의된 1~3만 허용한다
 */
@ConfigurationProperties("payment.compensation")
public record CompensationPolicy(@DefaultValue("3") int maxAttempts) {

    /** 시도 번호별 지연. 직전 보상 시도를 닫은 시각 기준이다. */
    private static final List<Duration> DELAYS =
            List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));

    public CompensationPolicy {
        if (maxAttempts < 1 || maxAttempts > DELAYS.size()) {
            throw new IllegalArgumentException("payment.compensation.max-attempts: 1 이상 3 이하여야 합니다");
        }
    }

    /** attemptNo(1부터)번째 보상 시도를 보내기 전에 기다리는 시간. */
    public Duration delayBefore(int attemptNo) {
        if (attemptNo < 1 || attemptNo > DELAYS.size()) {
            throw new IllegalArgumentException("지연이 정의되지 않은 보상 시도 번호입니다: " + attemptNo);
        }
        return DELAYS.get(attemptNo - 1);
    }
}
