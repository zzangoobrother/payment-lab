package com.paymentlab.payment.application;

/** 결제 요청 결과. created가 false면 멱등 재생으로 기존 결제를 돌려준 것이다. */
public record PayOutcome(PaymentView view, boolean created) {
}
