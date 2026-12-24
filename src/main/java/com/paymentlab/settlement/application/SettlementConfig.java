package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.BusinessCalendar;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
     * 환경에서 직접 읽는다. 결제 테이블의 provider는 대소문자를 구분하지 않으므로 대소문자만 다른 이름은 받지 않는다.
     */
    @Bean
    Set<String> settlementProviders(Environment environment) {
        return Binder.get(environment)
                .bind("payment.gateway.providers", Bindable.mapOf(String.class, Object.class))
                .map(providers -> {
                    requireDistinctIgnoringCase(providers.keySet());
                    return Collections.unmodifiableSet(new TreeSet<>(providers.keySet()));
                })
                .orElseGet(Set::of);
    }

    private static void requireDistinctIgnoringCase(Set<String> names) {
        Map<String, String> seen = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : names) {
            String other = seen.put(name, name);
            if (other != null) {
                throw new IllegalStateException(
                        "payment.gateway.providers에 대소문자만 다른 결제사 이름이 있습니다: " + other + ", " + name);
            }
        }
    }
}
