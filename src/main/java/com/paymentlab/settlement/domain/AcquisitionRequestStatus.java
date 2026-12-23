package com.paymentlab.settlement.domain;

/** 매입 청구 상태(설계 5.6). ACCEPTED, REJECTED, NETTED는 최종이다. */
public enum AcquisitionRequestStatus {
    /** 응답을 확정한 적 없음. submitCount가 0이면 한 번도 보내지 않았다 */
    CREATED,
    /** 보냈는데 응답을 확정하지 못함 */
    UNKNOWN,
    ACCEPTED,
    REJECTED,
    /** 매입 전에 취소되어 보내지 않음 */
    NETTED
}
