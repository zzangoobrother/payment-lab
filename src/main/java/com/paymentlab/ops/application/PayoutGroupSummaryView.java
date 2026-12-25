package com.paymentlab.ops.application;

import java.time.LocalDate;
import java.util.List;

/**
 * 지급 그룹 목록의 한 줄.
 *
 * @param payoutLoaded     지급 예정 레코드가 있는지. 없으면 netAmount, expectedDate는 null
 * @param unresolvedIssues 그 그룹의 미해결(WAITING, OPEN) 이슈 수
 */
public record PayoutGroupSummaryView(String payoutGroupId, boolean payoutLoaded, Long netAmount,
        LocalDate expectedDate, long unresolvedIssues) {

    /** 목록 응답. */
    public record Listing(List<PayoutGroupSummaryView> items) {
    }
}
