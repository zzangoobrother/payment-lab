package com.paymentlab.settlement.application;

/** 같은 조정 참조가 다른 내용으로 이미 기록됐다. */
public class AdjustmentRefConflictException extends RuntimeException {

    public AdjustmentRefConflictException(String adjustmentRef) {
        super("같은 조정 참조가 다른 내용으로 이미 기록됐습니다: " + adjustmentRef);
    }
}
