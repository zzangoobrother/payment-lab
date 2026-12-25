package com.paymentlab.settlement.application;

/** 마감 회차가 없다. */
public class SettlementCloseNotFoundException extends RuntimeException {

    public SettlementCloseNotFoundException(long settlementRunId) {
        super("마감 회차가 없습니다: settlementRunId=" + settlementRunId);
    }
}
