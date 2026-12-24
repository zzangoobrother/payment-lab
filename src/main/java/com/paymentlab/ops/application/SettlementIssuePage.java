package com.paymentlab.ops.application;

import java.util.List;

/** 대사 이슈 목록 응답. */
public record SettlementIssuePage(List<SettlementIssueView> items, int page, int size, long totalElements) {
}
