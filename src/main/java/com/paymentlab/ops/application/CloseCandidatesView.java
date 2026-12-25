package com.paymentlab.ops.application;

import java.time.LocalDate;
import java.util.List;

/**
 * 지금 마감하면 어떻게 되는지(4c 설계 5.9). 조회 시점의 값이므로 실제 준비 때와 다를 수 있다.
 *
 * @param preparedRun   끝나지 않은 회차. 있으면 평가하지 않으므로 나머지는 비어 있다
 * @param unmet         채우지 못한 선행 조건
 * @param policyVersion 그 영업일에 적용할 정책 버전. 없으면 null
 */
public record CloseCandidatesView(LocalDate businessDate, PreparedRun preparedRun, List<String> unmet,
        String policyVersion, List<Candidate> candidates, int pendingAdjustments) {

    public record PreparedRun(long id, LocalDate businessDate, int revision) {
    }

    /** @param exclusionReason 포함이면 null */
    public record Candidate(String provider, String payoutGroupId, boolean included, String exclusionReason,
            List<Long> openIssueIds, int closedIssueCount) {
    }
}
