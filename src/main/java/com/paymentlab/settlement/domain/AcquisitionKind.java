package com.paymentlab.settlement.domain;

/** 매입 청구 종류. 승인 원장은 PURCHASE, 취소 원장은 REFUND다(설계 5.6). */
public enum AcquisitionKind {
    PURCHASE,
    REFUND
}
