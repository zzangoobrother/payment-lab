package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.PaymentGateway;
import java.net.http.HttpClient;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayConfig {

    @Bean
    PaymentGateway paymentGateway(GatewayProperties properties) {
        // 기본 결제사 설정이 없으면 TX1 커밋 뒤에야 실패하므로 기동 시점에 막는다
        if (!properties.providers().containsKey(properties.defaultProvider())) {
            throw new IllegalStateException("payment.gateway.default-provider='" + properties.defaultProvider()
                    + "'에 해당하는 payment.gateway.providers 항목이 없습니다");
        }
        Map<String, RestClient> clients = new HashMap<>();
        properties.providers().forEach((name, provider) -> clients.put(name, restClient(provider)));
        return new HttpPaymentGateway(clients, properties.connectFailureAsNotSent());
    }

    /** 결제사별 RestClient. 리다이렉트는 따라가지 않는다. */
    static RestClient restClient(GatewayProperties.Provider provider) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(provider.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(provider.readTimeout());
        return RestClient.builder()
                .baseUrl(provider.baseUrl().toString())
                .requestFactory(requestFactory)
                .build();
    }
}
