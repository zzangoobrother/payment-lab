package com.paymentlab.payment.domain;

/** 취소 시도를 되돌릴 수 있는 근거. CANCELING에서 PAID/APPROVED로 복원할 때 반드시 필요하다. */
public enum CancelEvidence {
    /** 결제사가 취소를 명시적으로 거절했다. */
    GATEWAY_CANCEL_REJECTED,
    /** 결제사가 취소 요청을 처리하지 않았음이 확정됐다. */
    CONFIRMED_CANCEL_NOT_PROCESSED
}
