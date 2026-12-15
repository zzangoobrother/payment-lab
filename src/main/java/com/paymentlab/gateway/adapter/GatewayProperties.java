package com.paymentlab.gateway.adapter;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 결제사 연동 설정. 값이 없으면 기본값을 채운다.
 */
@ConfigurationProperties("payment.gateway")
public record GatewayProperties(String defaultProvider, Map<String, Provider> providers) {

    public GatewayProperties {
        if (defaultProvider == null || defaultProvider.isBlank()) {
            defaultProvider = "A";
        }
        providers = providers == null ? Map.of() : Map.copyOf(providers);
    }

    public record Provider(URI baseUrl, Duration connectTimeout, Duration readTimeout) {

        public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofMillis(300);
        public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(2);

        public Provider {
            connectTimeout = connectTimeout == null ? DEFAULT_CONNECT_TIMEOUT : connectTimeout;
            readTimeout = readTimeout == null ? DEFAULT_READ_TIMEOUT : readTimeout;
        }
    }
}
