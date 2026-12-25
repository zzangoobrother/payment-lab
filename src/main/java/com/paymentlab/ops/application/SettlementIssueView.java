package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 대사 이슈 응답. handling은 유형의 처리 구분(AUTO, MANUAL)이다.
 * 금액은 부호 있는 원 단위이며 없으면 null이고, difference는 actual − expected다.
 * 차이가 long 범위를 넘으면 difference만 null이다.
 *
 * @param closures 수동 종결 기록. 오래된 것부터이고 없으면 빈 목록이며, 다시 열린 이슈에도 남는다
 */
public record SettlementIssueView(long id, Long paymentId, String stage, String issueType, String sourceRef,
        String handling, String status, Long expectedAmount, Long actualAmount, Long difference, String provider,
        LocalDate businessDate, String detail, Instant firstSeenAt, Instant lastSeenAt, Instant resolvedAt,
        String resolutionRef, List<Closure> closures) {

    /** 수동 종결 한 건. adjustmentRef는 관련 조정이 없으면 null이다. */
    public record Closure(String reason, String adjustmentRef, String closedBy, Instant closedAt) {
    }
}
