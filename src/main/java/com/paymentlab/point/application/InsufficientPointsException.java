package com.paymentlab.point.application;

/** 사용할 수 있는 포인트가 요청액보다 적다. 예약 행은 만들어지지 않는다. */
public class InsufficientPointsException extends RuntimeException {

    public InsufficientPointsException() {
        super("사용 가능 포인트가 부족합니다");
    }
}
