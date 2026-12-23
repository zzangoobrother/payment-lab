package com.paymentlab.point.domain;

/** 포인트 원장 항목의 종류. 원장 부호는 EARN·RESTORE가 양수, USE·EXPIRE가 음수다. */
public enum PointLedgerAction {
    EARN, USE, RESTORE, EXPIRE
}
