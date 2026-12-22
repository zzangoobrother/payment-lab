package com.paymentlab.point.application;

import com.paymentlab.point.domain.PointReservation;

/** 예약 확정 결과. Blocked면 어떤 행도 바뀌지 않았다. */
public sealed interface ConfirmResult {

    record Confirmed(PointReservation reservation) implements ConfirmResult {
    }

    record Blocked(ConfirmBlock reason) implements ConfirmResult {
    }
}
