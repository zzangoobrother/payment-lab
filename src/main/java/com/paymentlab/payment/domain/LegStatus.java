package com.paymentlab.payment.domain;

/** PaymentLeg 상태. */
public enum LegStatus {
    PROCESSING,
    UNKNOWN,
    APPROVED,
    FAILED,
    CANCELING,
    CANCELED
}
