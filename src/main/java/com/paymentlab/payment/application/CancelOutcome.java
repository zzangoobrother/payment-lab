package com.paymentlab.payment.application;

/** 취소 요청 결과. view는 응답 시점의 결제 상태다. */
public record CancelOutcome(PaymentView view, CancelResultKind kind) {
}
