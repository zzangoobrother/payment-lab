package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.BusinessCalendar;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 정산 설정과 영업일 계산 빈. */
@Configuration
@EnableConfigurationProperties(SettlementProperties.class)
public class SettlementConfig {

    @Bean
    BusinessCalendar businessCalendar(SettlementProperties properties) {
        return new BusinessCalendar(properties.businessZone());
    }
}
