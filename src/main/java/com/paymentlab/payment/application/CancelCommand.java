package com.paymentlab.payment.application;

/** 카드 전액 취소 요청. 본문이 없으므로 멱등 키와 대상 결제 ID만 담는다. */
public record CancelCommand(String idempotencyKey, long paymentId) {
}
