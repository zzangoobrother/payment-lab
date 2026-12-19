package com.paymentlab.ops.application;

import java.time.Instant;

/** 운영 API가 보여 주는 복구 작업. 금액, 외부 거래 ID, 요청 ID는 포함하지 않는다. */
public record RecoveryTaskView(long taskId, String taskType, String state, long paymentId, long attemptId,
        int retryCount, int applyFailureCount, String lastOutcome, String lastFailure, Instant nextRunAt,
        Instant leaseUntil, Instant alertedAt, Instant parkedAt, Instant createdAt, Instant updatedAt) {
}
