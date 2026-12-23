package com.paymentlab.point.application;

/** 예약을 확정할 수 없는 이유(설계 5.7 영구 실패 조건). */
public enum ConfirmBlock {
    NO_RESERVATION, NOT_HELD, MEMBER_MISMATCH, AMOUNT_MISMATCH, ALLOCATION_MISMATCH, LOT_MISMATCH, RESERVED_UNDERFLOW
}
