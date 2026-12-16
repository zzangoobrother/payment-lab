package com.paymentlab.payment.domain;

/** 오류 코드를 가진 결제 도메인 예외. */
public class PaymentException extends RuntimeException {

    private final PaymentErrorCode code;

    public PaymentException(PaymentErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public PaymentErrorCode code() {
        return code;
    }
}
