package com.paymentlab.settlement.domain;

/** 마감 회차의 상태(4c 설계 5.3). 전이는 PREPARED에서 CLOSED 또는 ABORTED뿐이다. */
public enum SettlementRunStatus {
    PREPARED,
    CLOSED,
    ABORTED
}
