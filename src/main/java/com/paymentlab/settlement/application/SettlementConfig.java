package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.BusinessCalendar;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** 정산 설정과 영업일 계산 빈. */
@Configuration
@EnableConfigurationProperties(SettlementProperties.class)
public class SettlementConfig {

    @Bean
    BusinessCalendar businessCalendar(SettlementProperties properties) {
        return new BusinessCalendar(properties.businessZone());
    }

    /**
     * 설정된 결제사 이름(payment.gateway.providers의 키). settlement는 gateway.adapter를 import하지 않으므로
     * 환경에서 직접 읽는다.
     */
    @Bean
    Set<String> settlementProviders(Environment environment) {
        return Binder.get(environment)
                .bind("payment.gateway.providers", Bindable.mapOf(String.class, Object.class))
                .map(providers -> Collections.unmodifiableSet(new TreeSet<>(providers.keySet())))
                .orElseGet(Set::of);
    }
}
