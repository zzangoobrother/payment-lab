package com.paymentlab.recovery.domain;

/** 마지막 조회 시도의 결과, 또는 작업을 격리한 보상 취소의 결과. */
public enum RecoveryOutcome {
    NOT_FOUND,
    PENDING,
    INQUIRY_FAILED,
    AMOUNT_MISMATCH,
    LEGACY_NOT_FOUND_FINAL,
    CANCEL_CONFLICT,
    COMPENSATION_REJECTED,
    COMPENSATION_EXHAUSTED
}
