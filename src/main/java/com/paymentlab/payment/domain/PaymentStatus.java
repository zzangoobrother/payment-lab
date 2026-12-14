package com.paymentlab.payment.domain;

/** Payment 상태. PAID, FAILED만 최종 상태다. */
public enum PaymentStatus {
    PROCESSING,
    UNKNOWN,
    PAID,
    FAILED;

    public boolean isFinal() {
        return this == PAID || this == FAILED;
    }
}
