package com.paymentlab.ops.metrics;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 주기 집계 설정(payment.metrics.snapshot.*).
 *
 * @param enabled            스케줄러 사용 여부. 꺼도 묶음과 갱신 빈은 남는다(테스트가 직접 부른다)
 * @param interval           복구·DB 락 집계 간격(앞 실행이 끝난 뒤부터 잰다)
 * @param settlementInterval 정산·포인트 집계 간격
 */
@ConfigurationProperties("payment.metrics.snapshot")
record MetricsSnapshotProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("15s") Duration interval,
        @DefaultValue("1m") Duration settlementInterval) {

    MetricsSnapshotProperties {
        if (interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("payment.metrics.snapshot.interval: 양수여야 합니다");
        }
        if (settlementInterval.isZero() || settlementInterval.isNegative()) {
            throw new IllegalArgumentException("payment.metrics.snapshot.settlement-interval: 양수여야 합니다");
        }
    }
}
