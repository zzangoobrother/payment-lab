package com.paymentlab.settlement.application;

/** 정산 작업의 본문을 어느 스레드에서 돌리는지. */
public enum JobMode {
    /** 요청 스레드에서 끝까지 돌고 결과를 돌려준다. */
    SYNC,
    /** 시작만 요청 스레드에서 하고 본문은 {@link SettlementAsyncExecutor}에서 돈다. */
    ASYNC
}
