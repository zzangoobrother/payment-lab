package com.paymentlab.payment.domain;

/** Payment·Leg를 FAILED로 확정할 수 있는 근거. */
public enum FailureEvidence {
    /** 결제사가 검증을 통과한 거절 응답을 줬다. */
    GATEWAY_DECLINED,
    /** WINDOWED 시도에서 유효 기한이 지난 뒤에도 거래가 없음이 확인됐다(NOT_FOUND_FINAL). */
    CONFIRMED_NOT_PROCESSED
}
