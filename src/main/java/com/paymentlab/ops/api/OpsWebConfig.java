package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 운영 API 경로에만 인증 인터셉터를 건다. */
@Configuration
@EnableConfigurationProperties(OpsProperties.class)
public class OpsWebConfig implements WebMvcConfigurer {

    private final OpsProperties properties;

    public OpsWebConfig(OpsProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new OpsAuthInterceptor(properties)).addPathPatterns("/v1/ops/**");
    }
}
