package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** 운영 API 경로에만 인증 인터셉터를 건다. */
@Configuration
@EnableConfigurationProperties(OpsProperties.class)
public class OpsWebConfig implements WebMvcConfigurer {

    private final OpsProperties properties;
    private final JsonMapper jsonMapper;

    public OpsWebConfig(OpsProperties properties, JsonMapper jsonMapper) {
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new OpsAuthInterceptor(properties, jsonMapper)).addPathPatterns("/v1/ops/**");
    }
}
