package com.paymentlab.ops.api;

/** 이슈 수동 종결 요청 본문. adjustmentRef는 생략할 수 있다. 검증은 서비스가 한다. */
public record IssueCloseRequest(String reason, String adjustmentRef) {
}
