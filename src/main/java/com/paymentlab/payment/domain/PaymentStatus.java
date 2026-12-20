package com.paymentlab.payment.domain;

/** Payment 상태. PAID, FAILED, CANCELED가 최종 상태이며 CANCELING은 최종이 아니다. */
public enum PaymentStatus {
    PROCESSING,
    UNKNOWN,
    PAID,
    FAILED,
    CANCELING,
    CANCELED;

    public boolean isFinal() {
        return this == PAID || this == FAILED || this == CANCELED;
    }
}
