package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 조정 하나(4c 설계 5.8).
 *
 * @param externalAcquisitionId 그룹 전체에 대한 조정이면 null
 * @param includedIn            조정 항목이 들어간 회차. 대기 중이면 null
 */
public record AdjustmentView(long id, String adjustmentRef, String provider, String payoutGroupId,
        String externalAcquisitionId, long amount, String reason, String createdBy, Instant createdAt,
        IncludedIn includedIn) {

    public record IncludedIn(long settlementRunId, LocalDate businessDate, int revision, String status) {
    }

    public record Listing(List<AdjustmentView> items, int page, int size, long total) {
    }
}
