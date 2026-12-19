package com.paymentlab.recovery.domain;

/** 조회 결과를 반영하지 못한 이유. recovery_task.last_failure에 이름 그대로 기록된다. */
public enum ApplyFailure {
    APPLY_ROLLBACK,
    INQUIRY_EXCEPTION,
    UNKNOWN_TASK_TYPE,
    TASK_ATTEMPT_MISMATCH,
    TASK_OPERATION_MISMATCH,
    REQUEST_MISMATCH,
    MEMBERSHIP_MISMATCH,
    ATTEMPT_RESOLVED,
    PAYMENT_OR_LEG_NOT_OPEN
}
