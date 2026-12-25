package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.SettlementProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 일별 체인 스케줄 설정. SettlementScheduler 빈은 settlement.schedule.enabled가 true일 때만 등록한다(기본 꺼짐).
 * 주기 한 번을 실행하는 DailyChainWorker는 항상 있다.
 */
@Configuration
public class SettlementSchedulingConfig {

    @Configuration
    @ConditionalOnProperty(name = "settlement.schedule.enabled", havingValue = "true")
    static class SchedulerEnabledConfig {

        @Bean
        SettlementScheduler settlementScheduler(DailyChainWorker worker, SettlementProperties properties) {
            return new SettlementScheduler(worker, properties.schedule().pollInterval());
        }
    }
}
