package com.paymentlab.payment.api;

import com.paymentlab.payment.application.ClientProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** 결제 API 경로에만 인증 인터셉터를 건다. */
@Configuration
@EnableConfigurationProperties(ClientProperties.class)
public class PaymentWebConfig implements WebMvcConfigurer {

    private final ClientProperties properties;
    private final JsonMapper jsonMapper;

    public PaymentWebConfig(ClientProperties properties, JsonMapper jsonMapper) {
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ClientAuthInterceptor(properties, jsonMapper)).addPathPatterns("/v1/payments/**");
    }
}
