package com.paymentlab.payment.domain;

/** Payment 상태. PAID, FAILED, CANCELED가 최종 상태이며 CANCELING·RECOVERING은 최종이 아니다. */
public enum PaymentStatus {
    PROCESSING,
    UNKNOWN,
    PAID,
    FAILED,
    CANCELING,
    CANCELED,
    /** 카드 승인 뒤 포인트를 확정하지 못해 보상 취소를 진행 중이다. */
    RECOVERING;

    public boolean isFinal() {
        return this == PAID || this == FAILED || this == CANCELED;
    }
}
