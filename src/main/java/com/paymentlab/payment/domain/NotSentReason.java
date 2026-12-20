package com.paymentlab.payment.domain;

/** 시도가 결제사에 전달되지 않았거나 처리되지 않았음이 확정된 사유. */
public enum NotSentReason {
    /** 연결 자체를 만들지 못했다. */
    CONNECT_FAILED,
    /** 서킷브레이커가 열려 있어 보내지 않았다. */
    CIRCUIT_OPEN,
    /** 벌크헤드가 가득 차 보내지 않았다. */
    BULKHEAD_FULL,
    /** 결제사에서 처리되지 않았음이 조회로 확정됐다(WINDOWED 기한 만료). */
    CONFIRMED_NOT_PROCESSED
}
