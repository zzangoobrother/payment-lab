package com.paymentlab.payment.infrastructure;

/** 승인 원장의 Attempt가 가진 결제사와 거래 ID. 취소·취소 조회가 원거래를 가리킬 때 쓴다. */
public record AuthorizationReference(String provider, String extTxId) {
}
