package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.gateway.routing.ResilienceProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties({GatewayProperties.class, ResilienceProperties.class,
        SettlementGatewayProperties.class})
public class GatewayConfig {

    /** 결제사별 회로·Bulkhead. 설정된 결제사마다 하나씩 만든다. */
    @Bean
    ProviderCircuits providerCircuits(GatewayProperties properties, ResilienceProperties resilience) {
        return new ProviderCircuits(properties.providers().keySet(), resilience);
    }

    /** 공개 승인 포트. 승인 호출만 회로·Bulkhead로 보호한다. */
    @Bean
    PaymentGateway paymentGateway(GatewayProperties properties, ProviderCircuits circuits, MeterRegistry registry) {
        requireNoAllMethodRetry(properties.connectFailureAsNotSent());
        Map<String, RestClient> clients = new HashMap<>();
        properties.providers().forEach((name, provider) -> clients.put(name, restClient(provider)));
        // 타이머는 회로 래퍼 안쪽에 둔다. 회로·Bulkhead가 막은 요청이 0ms 호출로 섞이지 않게 한다
        PaymentGateway http = new HttpPaymentGateway(clients, properties.connectFailureAsNotSent());
        return new ResilientPaymentGateway(new MeteredPaymentGateway(http, new GatewayCallTimer(registry)), circuits);
    }

    /** 청구 전송·파일 내려받기 포트. 승인용 회로·Bulkhead를 거치지 않고 timeout만 따로 둔다. */
    @Bean
    SettlementGateway settlementGateway(GatewayProperties properties, SettlementGatewayProperties settlement,
            MeterRegistry registry) {
        requireNoAllMethodRetryForSettlement();
        Map<String, RestClient> clients = new HashMap<>();
        properties.providers().forEach((name, provider) -> clients.put(name, restClient(
                new GatewayProperties.Provider(provider.baseUrl(), settlement.connectTimeout(),
                        settlement.readTimeout()))));
        return new MeteredSettlementGateway(new HttpSettlementGateway(clients), new GatewayCallTimer(registry));
    }

    /**
     * POST 자동 재전송이 켜져 있으면 연결 실패의 "보내지 않음" 판정이 틀릴 수 있어(이중 승인 위험) 기동을 거부한다.
     * 메시지에는 속성 이름만 담는다.
     */
    static void requireNoAllMethodRetry(boolean connectFailureAsNotSent) {
        if (connectFailureAsNotSent && allMethodRetryEnabled()) {
            throw new IllegalStateException("jdk.httpclient.enableAllMethodRetry와 "
                    + "payment.gateway.connect-failure-as-not-sent=true는 함께 쓸 수 없습니다");
        }
    }

    /**
     * 정산 전송은 실행 한 번에 청구를 한 번만 보낸다. POST 자동 재전송이 켜지면 이 계약과 전송 횟수 기록이 깨지므로,
     * 승인 쪽의 connect-failure-as-not-sent 값과 무관하게 기동을 거부한다.
     */
    static void requireNoAllMethodRetryForSettlement() {
        if (allMethodRetryEnabled()) {
            throw new IllegalStateException("정산 전송에는 jdk.httpclient.enableAllMethodRetry를 켤 수 없습니다");
        }
    }

    /**
     * JDK HttpClient(MultiExchange)의 해석을 따른다: 속성이 없으면 꺼짐, 빈 문자열이면 켜짐, 그 외에는 Boolean.parseBoolean.
     * JVM 시스템 속성만 본다(net.properties 파일은 확인하지 않는다).
     */
    private static boolean allMethodRetryEnabled() {
        String value = System.getProperty("jdk.httpclient.enableAllMethodRetry");
        if (value == null) {
            return false;
        }
        return value.isEmpty() || Boolean.parseBoolean(value);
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
