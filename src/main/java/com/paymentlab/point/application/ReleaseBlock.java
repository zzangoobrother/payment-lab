package com.paymentlab.point.application;

/** 예약을 안전하게 해제할 수 없는 이유. */
public enum ReleaseBlock {
    NO_RESERVATION, NOT_HELD, MEMBER_MISMATCH, AMOUNT_MISMATCH,
    ALLOCATION_MISMATCH, LOT_MISMATCH, RESERVED_UNDERFLOW
}
