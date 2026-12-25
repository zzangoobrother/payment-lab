package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 마감 회차 하나와 준비 때 고정한 대상(4c 설계 5.9).
 *
 * @param targets 준비한 순서. 제외한 후보도 들어 있다
 */
public record SettlementCloseView(Summary run, List<Target> targets) {

    /** 회차의 머리 값. 상태에 해당하지 않는 값은 null이다. */
    public record Summary(long id, LocalDate businessDate, int revision, String status, String policyVersion,
            String snapshotHash, int itemCount, String preparedBy, String prepareReason, Instant preparedAt,
            Instant closedAt, String abortedBy, String abortReason, Instant abortedAt) {
    }

    /** 조정 대상은 provider와 payoutGroupId가 null이다. */
    public record Target(String kind, String sourceRef, String provider, String payoutGroupId, String disposition,
            String exclusionReason, int openIssueCount, int closedIssueCount, boolean processed) {
    }

    public record Listing(List<Summary> items, int page, int size, long total) {
    }
}
