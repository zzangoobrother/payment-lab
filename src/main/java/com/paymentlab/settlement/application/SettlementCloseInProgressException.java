package com.paymentlab.settlement.application;

import java.time.LocalDate;

/** 끝나지 않은 마감 회차가 있어 작업을 시작할 수 없다(4c 설계 5.3 "미완료 회차의 보호"). */
public class SettlementCloseInProgressException extends RuntimeException {

    private final long settlementRunId;
    private final LocalDate businessDate;

    public SettlementCloseInProgressException(long settlementRunId, LocalDate businessDate) {
        super("끝나지 않은 마감 회차가 있습니다: settlementRunId=" + settlementRunId + ", businessDate=" + businessDate);
        this.settlementRunId = settlementRunId;
        this.businessDate = businessDate;
    }

    public long settlementRunId() {
        return settlementRunId;
    }

    public LocalDate businessDate() {
        return businessDate;
    }
}
