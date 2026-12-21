package com.paymentlab.gateway.routing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 라우팅 설정(payment.routing.*).
 *
 * @param refreshInterval 정책 스냅샷 갱신 간격(이전 실행이 끝난 뒤부터 잰다)
 */
@ConfigurationProperties("payment.routing")
public record RoutingProperties(@DefaultValue("30s") Duration refreshInterval) {

    public RoutingProperties {
        if (refreshInterval.isZero() || refreshInterval.isNegative()) {
            throw new IllegalArgumentException("payment.routing.refresh-interval: 양수여야 합니다");
        }
    }
}
