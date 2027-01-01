package com.paymentlab.order.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** 주문 등록 API 경로에만 주문 서비스의 비밀값을 건다. */
@Configuration
class OrderWebConfig implements WebMvcConfigurer {

    private final String registrationToken;
    private final JsonMapper jsonMapper;

    OrderWebConfig(@Value("${payment.order.registration-token:}") String registrationToken, JsonMapper jsonMapper) {
        this.registrationToken = registrationToken;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new OrderRegistrationAuthInterceptor(registrationToken, jsonMapper))
                .addPathPatterns("/v1/internal/orders/**");
    }
}
