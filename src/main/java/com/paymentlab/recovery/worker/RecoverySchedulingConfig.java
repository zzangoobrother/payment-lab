package com.paymentlab.recovery.worker;

import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.application.RecoveryPuller;
import com.paymentlab.recovery.application.RecoveryWorker;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 복구 설정. RecoveryProperties는 enabled와 무관하게 등록하고, RecoveryScheduler 빈은
 * payment.recovery.enabled가 true(기본)일 때만 등록한다. 복구 루프는 RecoveryScheduler의 전용 스레드에서 돌며 @EnableScheduling과 무관하다.
 */
@Configuration
@EnableConfigurationProperties(RecoveryProperties.class)
public class RecoverySchedulingConfig {

    @Configuration
    @ConditionalOnProperty(name = "payment.recovery.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulerEnabledConfig {

        @Bean
        RecoveryScheduler recoveryScheduler(RecoveryWorker worker, RecoveryPuller puller, ProviderCircuits circuits,
                RecoveryProperties properties, Clock clock) {
            return new RecoveryScheduler(worker, puller, circuits, properties, clock);
        }
    }
}
