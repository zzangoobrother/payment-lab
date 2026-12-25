package com.paymentlab.settlement.domain;

/** 회차에서 제외한 사유(4c 설계 5.3). 선언 순서가 판정 순서이며 처음 맞는 사유로 제외한다. */
public enum ExclusionReason {
    NO_PAYOUT,
    NOT_FINAL,
    NO_FEE_RULE,
    AMOUNT_OVERFLOW,
    OPEN_ISSUE,
    VERDICT_CHANGED
}
