package com.paymentlab.settlement.application;

/** 비동기 실행기에 여유가 없어 받지 않았다. 실행 기록은 만들지 않는다. */
public class SettlementAsyncBusyException extends RuntimeException {

    public SettlementAsyncBusyException() {
        super("비동기 정산 실행기에 여유가 없습니다");
    }
}
