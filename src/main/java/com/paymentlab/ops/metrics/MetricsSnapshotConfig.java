package com.paymentlab.ops.metrics;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 주기 집계의 설정과 스케줄러. 끄면 스케줄러만 없고 묶음과 갱신 빈은 남는다. */
@Configuration
@EnableConfigurationProperties(MetricsSnapshotProperties.class)
class MetricsSnapshotConfig {

    @Bean
    @ConditionalOnProperty(name = "payment.metrics.snapshot.enabled", havingValue = "true", matchIfMissing = true)
    MetricsSnapshotScheduler metricsSnapshotScheduler(MetricsSnapshotRefresher refresher,
            MetricsSnapshotProperties properties) {
        return new MetricsSnapshotScheduler(refresher, properties);
    }
}
