package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SettlementRunStatus;

/** PREPARED 회차만 포기할 수 있다(4c 설계 5.3). */
public class SettlementCloseNotAbortableException extends RuntimeException {

    public SettlementCloseNotAbortableException(long settlementRunId, SettlementRunStatus status) {
        super("포기할 수 없는 회차입니다: settlementRunId=" + settlementRunId + ", status=" + status);
    }
}
