package com.paymentlab.payment.domain;

/** PaymentAttempt 상태. NOT_SENT는 결제사에서 처리되지 않았음이 확정된 경우다. */
public enum AttemptStatus {
    SENDING,
    UNKNOWN,
    SUCCEEDED,
    REJECTED,
    NOT_SENT
}
