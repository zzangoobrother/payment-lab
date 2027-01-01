package com.paymentlab.payment.domain;

/** 취소 건의 상태. 진행 중(IN_PROGRESS)에서만 나머지 셋 중 하나로 닫힌다. */
public enum CancelStatus {
    IN_PROGRESS,
    COMPLETED,
    /** 결제사가 거절했다. */
    REJECTED,
    /** 결제사가 처리하지 않았음이 확정됐다. */
    NOT_PROCESSED
}
