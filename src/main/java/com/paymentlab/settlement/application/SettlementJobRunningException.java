package com.paymentlab.settlement.application;

/** 배타 관계인 정산 작업이 실행 중이라 시작할 수 없다. */
public class SettlementJobRunningException extends RuntimeException {

    public SettlementJobRunningException(JobRequest request) {
        super("배타 관계인 정산 작업이 실행 중입니다: " + request.type() + " " + request.scope());
    }

    public SettlementJobRunningException(String message) {
        super(message);
    }
}
