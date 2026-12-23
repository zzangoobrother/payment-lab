package com.paymentlab.settlement.application;

/** 실행 중인 작업에 넘기는 값. */
public record RunContext(long runId, JobRequest request, RunCounters counters) {
}
