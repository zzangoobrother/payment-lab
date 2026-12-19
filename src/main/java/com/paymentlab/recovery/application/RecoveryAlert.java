package com.paymentlab.recovery.application;

import com.paymentlab.recovery.domain.RecoveryOutcome;
import java.time.Duration;

/** 장기 미확정 알림에 쓰는 값. 식별자와 상태만 담는다. taskType으로 승인·취소 문구를 고른다. lastOutcome은 첫 조회 전이면 null이다. */
public record RecoveryAlert(String taskType, long paymentId, long attemptId, int retryCount, Duration elapsed,
        RecoveryOutcome lastOutcome) {
}
