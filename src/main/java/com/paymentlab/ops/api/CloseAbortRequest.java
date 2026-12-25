package com.paymentlab.ops.api;

/** 마감 회차 포기 요청 본문. 검증은 서비스가 한다. */
public record CloseAbortRequest(String reason) {
}
