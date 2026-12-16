package com.paymentlab.payment.domain;

/** 결제 도메인 오류 코드. */
public enum PaymentErrorCode {
    IDEMPOTENCY_KEY_REQUIRED,
    INVALID_REQUEST,
    UNSUPPORTED_PAYMENT_METHOD,
    ORDER_NOT_FOUND,
    AMOUNT_MISMATCH,
    IDEMPOTENCY_KEY_REUSED,
    ORDER_ALREADY_HAS_ACTIVE_PAYMENT,
    PAYMENT_NOT_FOUND
}
