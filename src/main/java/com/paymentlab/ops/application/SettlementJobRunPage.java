package com.paymentlab.ops.application;

import java.util.List;

/** 정산 작업 실행 기록 목록 응답. */
public record SettlementJobRunPage(List<SettlementJobRunView> items, int page, int size, long totalElements) {
}
