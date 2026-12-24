package com.paymentlab.ops.application;

/** 운영 API 오류 코드. ProblemDetail의 code 속성으로 내려간다. */
public enum OpsErrorCode {
    OPS_UNAUTHORIZED,
    INVALID_REQUEST,
    TASK_NOT_FOUND,
    TASK_IN_PROGRESS,
    TASK_DONE,
    OPS_RETRY_NOT_ALLOWED,
    EARN_REF_CONFLICT,
    POINT_BALANCE_LIMIT_EXCEEDED,
    SETTLEMENT_JOB_RUNNING,
    SETTLEMENT_SOURCE_UNAVAILABLE,
    SOURCE_FILE_REJECTED,
    ISSUE_NOT_FOUND
}
