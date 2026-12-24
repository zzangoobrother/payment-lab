package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 대사 이슈 응답. handling은 유형의 처리 구분(AUTO, MANUAL)이다.
 * 금액은 부호 있는 원 단위이며 없으면 null이고, difference는 actual − expected다.
 * 차이가 long 범위를 넘으면 difference만 null이다.
 */
public record SettlementIssueView(long id, Long paymentId, String stage, String issueType, String sourceRef,
        String handling, String status, Long expectedAmount, Long actualAmount, Long difference, String provider,
        LocalDate businessDate, String detail, Instant firstSeenAt, Instant lastSeenAt, Instant resolvedAt,
        String resolutionRef) {
}
