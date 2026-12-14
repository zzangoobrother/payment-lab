package com.paymentlab.payment.domain;

/** PaymentAttempt 상태. */
public enum AttemptStatus {
    SENDING,
    UNKNOWN,
    SUCCEEDED,
    REJECTED
}
