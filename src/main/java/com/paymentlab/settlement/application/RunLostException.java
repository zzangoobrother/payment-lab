package com.paymentlab.settlement.application;

/** 실행이 더 이상 RUNNING이 아니어서(중단 처리됨) 쓰지 않고 멈춰야 한다. */
public class RunLostException extends RuntimeException {

    private final long runId;

    public RunLostException(long runId) {
        super("정산 실행의 소유를 잃었습니다: runId=" + runId);
        this.runId = runId;
    }

    public long runId() {
        return runId;
    }
}
