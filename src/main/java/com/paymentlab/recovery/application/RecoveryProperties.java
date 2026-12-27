package com.paymentlab.recovery.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 복구 작업자 설정(payment.recovery.*).
 *
 * @param enabled         스케줄러 사용 여부. 꺼도 작업자 빈은 남는다(테스트가 runOnce를 직접 부른다)
 * @param pollInterval    스케줄러 실행 간격(이전 실행이 끝난 뒤부터 잰다)
 * @param maxTasksPerRun  한 번의 실행에서 처리할 최대 작업 수
 * @param taskLease       작업 선점 유지 시간. 조회 최대 시간과 반영 트랜잭션 시간보다 충분히 길어야 한다
 * @param alertAfter      Attempt 생성 후 이 시간이 지나도 미확정이면 알림을 남긴다
 * @param maxApplyFailures 연속 반영 실패가 이 횟수에 닿으면 작업을 PARKED로 격리한다(결제사 미확정은 세지 않는다)
 * @param probeInterval    의심스러운 결제사를 정찰하는 간격이자, 살아 있는 결제사의 밀린 작업을 다시 확인하는 간격
 */
@ConfigurationProperties("payment.recovery")
public record RecoveryProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("10") int maxTasksPerRun,
        @DefaultValue("30s") Duration taskLease,
        @DefaultValue("30m") Duration alertAfter,
        @DefaultValue("3") int maxApplyFailures,
        @DefaultValue("30s") Duration probeInterval) {

    public RecoveryProperties {
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("payment.recovery.poll-interval: 양수여야 합니다");
        }
        if (maxTasksPerRun < 1) {
            throw new IllegalArgumentException("payment.recovery.max-tasks-per-run: 1 이상이어야 합니다");
        }
        if (taskLease.isZero() || taskLease.isNegative()) {
            throw new IllegalArgumentException("payment.recovery.task-lease: 양수여야 합니다");
        }
        if (alertAfter.isNegative()) {
            throw new IllegalArgumentException("payment.recovery.alert-after: 음수일 수 없습니다");
        }
        if (maxApplyFailures < 1) {
            throw new IllegalArgumentException("payment.recovery.max-apply-failures: 1 이상이어야 합니다");
        }
        if (probeInterval.isZero() || probeInterval.isNegative()) {
            throw new IllegalArgumentException("payment.recovery.probe-interval: 양수여야 합니다");
        }
    }
}
