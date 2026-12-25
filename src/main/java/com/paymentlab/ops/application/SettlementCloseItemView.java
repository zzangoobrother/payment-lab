package com.paymentlab.ops.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 회차에 들어간 항목 하나(4c 설계 5.4). 저장한 값 그대로이며 종류(그룹·조정)에 해당하지 않는 값은 null이다.
 */
public record SettlementCloseItemView(long id, long settlementRunId, String kind, String sourceRef, String provider,
        String payoutGroupId, LocalDate expectedDate, String payoutStatus, Long purchaseSum, Long refundSum,
        Long ourNet, String policyVersion, BigDecimal feeRate, Long ourFee, Long payoutNet, Long payoutFee,
        Long payoutGross, Long expectedDeposit, Integer closedIssueCount, Long adjustmentId, String adjustmentRef,
        String externalAcquisitionId, Long amount, String reason, Instant createdAt) {

    /** 그룹 항목의 구성 거래 하나. */
    public record Line(String externalAcquisitionId, String requestId, String kind, long resultAmount,
            Long requestAmount, Long paymentEntryId, Long paymentId, boolean counted, String exclusion,
            long acquisitionRecordId) {
    }

    /**
     * 확정한 그룹 항목의 근거.
     *
     * @param adjustments 이 항목을 대상으로 한 조정. 최근에 기록한 것부터
     */
    public record Detail(SettlementCloseView.Summary run, SettlementCloseItemView item, List<Line> lines,
            List<AdjustmentView> adjustments) {
    }

    public record Listing(List<SettlementCloseItemView> items, int page, int size, long total) {
    }
}
