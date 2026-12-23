package com.paymentlab.settlement.domain;

/** 작업 실행 상태. RUNNING이 아닌 실행은 끝난 실행이며 다시 바뀌지 않는다. */
public enum JobRunStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    ABANDONED
}
