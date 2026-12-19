package com.paymentlab.recovery.worker;

import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.application.RecoveryWorker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 복구 설정. RecoveryProperties는 enabled와 무관하게 등록하고, 스케줄링과 RecoveryScheduler는
 * payment.recovery.enabled가 true(기본)일 때만 켠다. 앱에서 @EnableScheduling은 여기에만 둔다.
 */
@Configuration
@EnableConfigurationProperties(RecoveryProperties.class)
public class RecoverySchedulingConfig {

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "payment.recovery.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulerEnabledConfig {

        @Bean
        RecoveryScheduler recoveryScheduler(RecoveryWorker worker) {
            return new RecoveryScheduler(worker);
        }
    }
}
