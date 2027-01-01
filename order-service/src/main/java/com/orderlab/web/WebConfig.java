package com.orderlab.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** 호출 방향마다 다른 비밀값을 건다(설계 5.1). */
@Configuration
class WebConfig implements WebMvcConfigurer {

    private final String clientToken;
    private final String paymentEventToken;
    private final JsonMapper jsonMapper;

    WebConfig(@Value("${order.client-token}") String clientToken,
            @Value("${order.payment-event-token}") String paymentEventToken, JsonMapper jsonMapper) {
        this.clientToken = clientToken;
        this.paymentEventToken = paymentEventToken;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new TokenInterceptor("X-Client-Token", clientToken, jsonMapper))
                .addPathPatterns("/v1/orders/**");
        registry.addInterceptor(new TokenInterceptor("X-Service-Token", paymentEventToken, jsonMapper))
                .addPathPatterns("/v1/payment-events/**");
    }
}
