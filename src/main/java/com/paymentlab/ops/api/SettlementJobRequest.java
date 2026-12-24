package com.paymentlab.ops.api;

/** 정산 작업 실행 요청. 값의 검증은 서비스가 한다. provider는 대사(RECONCILE)면 생략한다. */
public record SettlementJobRequest(String jobType, String businessDate, String provider, String reason) {
}
