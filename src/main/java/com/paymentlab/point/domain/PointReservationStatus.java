package com.paymentlab.point.domain;

/** 예약 상태. HELD → CONFIRMED | RELEASED, CONFIRMED → RESTORED. */
public enum PointReservationStatus {
    HELD, CONFIRMED, RELEASED, RESTORED
}
