package com.paymentlab.support;

import com.paymentlab.recovery.application.RecoveryJitter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** 백오프 간격을 결정적으로 만들기 위해 jitter를 항상 1.0으로 고정한다. */
@TestConfiguration
public class TestRecoveryConfig {

    @Bean
    @Primary
    RecoveryJitter fixedRecoveryJitter() {
        return new RecoveryJitter() {
            @Override
            public double factor() {
                return 1.0;
            }
        };
    }
}
