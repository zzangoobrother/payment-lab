package com.paymentlab.gateway.adapter;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 청구 전송·파일 내려받기의 timeout(settlement.gateway.*, 설계 5.10). 주소는 payment.gateway.providers의 것을 쓴다.
 * 값이 없으면 승인용 기본 timeout을 쓰고, 0 이하면 기동에 실패한다.
 */
@ConfigurationProperties("settlement.gateway")
public record SettlementGatewayProperties(Duration connectTimeout, Duration readTimeout) {

    public SettlementGatewayProperties {
        connectTimeout = connectTimeout == null ? GatewayProperties.Provider.DEFAULT_CONNECT_TIMEOUT : connectTimeout;
        readTimeout = readTimeout == null ? GatewayProperties.Provider.DEFAULT_READ_TIMEOUT : readTimeout;
        if (connectTimeout.isZero() || connectTimeout.isNegative()) {
            throw new IllegalArgumentException("settlement.gateway.connect-timeout: 양수여야 합니다");
        }
        if (readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("settlement.gateway.read-timeout: 양수여야 합니다");
        }
    }
}
