package com.paymentlab.gateway.port;

/** 조회가 실패한 종류. */
public enum InquiryFailure {
    /** 결제사가 답하지 못했다: 응답 타임아웃, 통신 오류, HTTP 5xx. */
    NO_RESPONSE,
    /** 답은 왔지만 믿을 수 없다. */
    UNTRUSTED
}
