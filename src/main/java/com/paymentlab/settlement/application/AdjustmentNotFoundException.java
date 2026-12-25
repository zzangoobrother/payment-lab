package com.paymentlab.settlement.application;

/** 없는 조정 참조다. */
public class AdjustmentNotFoundException extends RuntimeException {

    public AdjustmentNotFoundException(String adjustmentRef) {
        super("조정이 없습니다: " + adjustmentRef);
    }
}
