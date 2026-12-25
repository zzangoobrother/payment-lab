package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.domain.ExclusionReason;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.domain.Verdict;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 지급 그룹 하나를 회차에 넣을지 정하는 판정(4c 설계 5.3). DB를 읽지 않는다. */
public final class CloseRules {

    /** 지급 묶음의 유형. 딸린 이슈이고 재확인하는 대상이다. 입금 층은 마감 조건이 아니다. */
    private static final Set<IssueType> PAYOUT_TYPES = Collections.unmodifiableSet(EnumSet.of(
            IssueType.PAYOUT_MISSING, IssueType.PAYOUT_UNVERIFIED, IssueType.PAYOUT_GROSS_MISMATCH,
            IssueType.FEE_MISMATCH, IssueType.NEGATIVE_PAYOUT, IssueType.PAYOUT_HELD));

    /** 지급 그룹에 딸린 이슈 하나. */
    public record AttachedIssue(long id, IssueStage stage, String sourceRef, IssueType type, IssueStatus status,
            Long expectedAmount, Long actualAmount) {
    }

    /**
     * @param reason 제외 사유. 포함이면 null
     * @param openIssueIds 미해결(WAITING·OPEN)인 딸린 이슈의 ID. 오름차순
     * @param closedIssueCount 수동 종결(CLOSED)한 딸린 이슈의 수
     */
    public record Decision(TargetDisposition disposition, ExclusionReason reason, List<Long> openIssueIds,
            int closedIssueCount) {
    }

    private CloseRules() {
    }

    public static Set<IssueType> payoutTypes() {
        return PAYOUT_TYPES;
    }

    public static Decision decide(PayoutGroupFacts facts, List<Member> members, List<AttachedIssue> attached) {
        List<Long> openIssueIds = attached.stream()
                .filter(issue -> issue.status().isUnresolved())
                .map(AttachedIssue::id)
                .sorted()
                .toList();
        int closedIssueCount = (int) attached.stream()
                .filter(issue -> issue.status() == IssueStatus.CLOSED)
                .count();
        ExclusionReason reason = exclusionOf(facts, members, attached, !openIssueIds.isEmpty());
        return new Decision(reason == null ? TargetDisposition.INCLUDED : TargetDisposition.EXCLUDED, reason,
                openIssueIds, closedIssueCount);
    }

    /** 위에서부터 처음 맞는 사유. 하나도 맞지 않으면 null. */
    private static ExclusionReason exclusionOf(PayoutGroupFacts facts, List<Member> members,
            List<AttachedIssue> attached, boolean hasOpenIssue) {
        if (facts.payout() == null) {
            return ExclusionReason.NO_PAYOUT;
        }
        if (!facts.finalLoaded()) {
            return ExclusionReason.NOT_FINAL;
        }
        if (facts.feeRate() == null) {
            return ExclusionReason.NO_FEE_RULE;
        }
        if (!SnapshotAmounts.of(facts, members).complete()) {
            return ExclusionReason.AMOUNT_OVERFLOW;
        }
        if (hasOpenIssue) {
            return ExclusionReason.OPEN_ISSUE;
        }
        return verdictsMatchClosedIssues(facts, attached) ? null : ExclusionReason.VERDICT_CHANGED;
    }

    /** 고정할 정책으로 다시 판정한 발견이 모두 같은 금액으로 수동 종결돼 있는지 본다. */
    private static boolean verdictsMatchClosedIssues(PayoutGroupFacts facts, List<AttachedIssue> attached) {
        String groupRef = SourceRef.of("PAYOUT", facts.key().provider(), facts.key().payoutGroupId());
        return DepositRules.judgeGroup(facts).entrySet().stream()
                .filter(entry -> PAYOUT_TYPES.contains(entry.getKey()))
                .allMatch(entry -> !(entry.getValue() instanceof Verdict.Raise raise)
                        || attached.stream().anyMatch(issue -> issue.stage() == IssueStage.DEPOSIT
                                && issue.sourceRef().equals(groupRef)
                                && issue.type() == entry.getKey()
                                && issue.status() == IssueStatus.CLOSED
                                && Objects.equals(issue.expectedAmount(), raise.expectedAmount())
                                && Objects.equals(issue.actualAmount(), raise.actualAmount())));
    }
}
