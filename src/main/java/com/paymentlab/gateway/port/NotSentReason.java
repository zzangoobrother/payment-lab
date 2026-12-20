package com.paymentlab.gateway.port;

/** 요청이 결제사에 전달되지 않았음이 확실한 사유. 연결이 성립하기 전의 실패만 해당한다. */
public enum NotSentReason {
    CONNECT_FAILED,
    CIRCUIT_OPEN,
    BULKHEAD_FULL
}
