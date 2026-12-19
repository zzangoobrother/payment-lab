package com.paymentlab.payment.application;

/** 취소 요청의 응답 종류. 컨트롤러가 CANCELED는 200, IN_PROGRESS는 202, REJECTED는 422로 옮긴다. */
public enum CancelResultKind {
    CANCELED,
    IN_PROGRESS,
    REJECTED
}
