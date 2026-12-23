package com.paymentlab.point.application;

/** 같은 earnRef가 다른 내용(회원·금액·만료 시각)으로 이미 적립됐다. 메시지에는 요청 값을 담지 않는다. */
public class EarnConflictException extends RuntimeException {

    public EarnConflictException() {
        super("같은 earnRef가 다른 내용으로 이미 적립됐습니다");
    }
}
