package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.CloseRules.AttachedIssue;
import com.paymentlab.settlement.application.CloseRules.Decision;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupFacts.PayoutView;
import com.paymentlab.settlement.domain.ExclusionReason;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.TargetDisposition;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 지급 그룹의 포함·제외 판정(4c 설계 5.3). 기준 사실은 순매입 210,000원, 요율 0.015인 정상 그룹이다. */
class CloseRulesTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long N = 210_000;
    private static final long FEE = 3_150;
    private static final long NET = 206_850;
    private static final BigDecimal RATE = new BigDecimal("0.015000");
    private static final String GROUP_REF = "PAYOUT:A:G-1";

    /** 기준 사실에서 바꿀 값만 적는다. */
    private static final class Facts {
        private PayoutView payout = view("SCHEDULED", NET, FEE);
        private boolean finalLoaded = true;
        private BigDecimal feeRate = RATE;
        private Long depositSum = 0L;
        private LocalDate today = DAY.plusDays(1);

        private Facts payout(PayoutView value) {
            payout = value;
            return this;
        }

        private Facts finalLoaded(boolean value) {
            finalLoaded = value;
            return this;
        }

        private Facts feeRate(BigDecimal value) {
            feeRate = value;
            return this;
        }

        private Facts today(int daysAfter) {
            today = DAY.plusDays(daysAfter);
            return this;
        }

        private PayoutGroupFacts build() {
            return new PayoutGroupFacts(new PayoutGroupKey("A", "G-1"), payout, DAY, true, finalLoaded, N, "1",
                    feeRate, depositSum, today, 1);
        }
    }

    private static Facts facts() {
        return new Facts();
    }

    private static PayoutView view(String status, long netAmount, long feeAmount) {
        return new PayoutView(5L, status, netAmount, feeAmount, DAY.plusDays(2));
    }

    private static List<Member> members() {
        return List.of(member(1, N));
    }

    private static Member member(long id, long amount) {
        return new Member(id, "EXT-" + id, "REQ-" + id, "PURCHASE", amount, id, id, amount, true, null);
    }

    private static AttachedIssue issue(long id, IssueStage stage, String ref, IssueType type, IssueStatus status) {
        return new AttachedIssue(id, stage, ref, type, status, null, null);
    }

    private static AttachedIssue deposit(long id, IssueType type, IssueStatus status, Long expected, Long actual) {
        return new AttachedIssue(id, IssueStage.DEPOSIT, GROUP_REF, type, status, expected, actual);
    }

    private static Decision decide(Facts facts, AttachedIssue... attached) {
        return CloseRules.decide(facts.build(), members(), List.of(attached));
    }

    private static void assertExcluded(Decision decision, ExclusionReason reason) {
        assertThat(decision.disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(decision.reason()).isEqualTo(reason);
    }

    private static void assertIncluded(Decision decision) {
        assertThat(decision.disposition()).isEqualTo(TargetDisposition.INCLUDED);
        assertThat(decision.reason()).isNull();
    }

    @Test
    void cleanGroupIsIncluded() {
        Decision decision = decide(facts());

        assertIncluded(decision);
        assertThat(decision.openIssueIds()).isEmpty();
        assertThat(decision.closedIssueCount()).isZero();
    }

    @Test
    void missingPayoutIsExcludedBeforeEverythingElse() {
        Decision decision = decide(facts().payout(null).finalLoaded(false).feeRate(null),
                deposit(3, IssueType.PAYOUT_MISSING, IssueStatus.OPEN, null, null));

        assertExcluded(decision, ExclusionReason.NO_PAYOUT);
        // 제외 사유와 무관하게 미해결 이슈를 채운다
        assertThat(decision.openIssueIds()).containsExactly(3L);
    }

    @Test
    void partialOnlyIsNotFinalEvenWhenItsIssueIsClosed() {
        Decision decision = decide(facts().finalLoaded(false).feeRate(null),
                deposit(3, IssueType.PAYOUT_UNVERIFIED, IssueStatus.CLOSED, null, null));

        assertExcluded(decision, ExclusionReason.NOT_FINAL);
        assertThat(decision.closedIssueCount()).isEqualTo(1);
    }

    @Test
    void missingRateIsNoFeeRule() {
        assertExcluded(decide(facts().feeRate(null),
                deposit(3, IssueType.FEE_MISMATCH, IssueStatus.OPEN, null, FEE)), ExclusionReason.NO_FEE_RULE);
    }

    @Test
    void amountOverflowIsExcluded() {
        List<Member> huge = List.of(member(1, Long.MAX_VALUE), member(2, Long.MAX_VALUE));

        Decision decision = CloseRules.decide(facts().build(), huge,
                List.of(deposit(3, IssueType.PAYOUT_GROSS_MISMATCH, IssueStatus.OPEN, null, null)));

        assertExcluded(decision, ExclusionReason.AMOUNT_OVERFLOW);
    }

    @Test
    void waitingOrOpenAttachedIssueIsOpenIssueWithItsIds() {
        Decision decision = decide(facts(),
                issue(9, IssueStage.ACQUISITION, "ENTRY:1", IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.OPEN),
                issue(4, IssueStage.AUTHORIZATION, "AUTH:A:REQ", IssueType.EXTERNAL_MISSING, IssueStatus.WAITING),
                issue(7, IssueStage.ACQUISITION, "SRC:ACQUISITIONS:A:EXT-1:1:3", IssueType.SOURCE_CONFLICT,
                        IssueStatus.OPEN),
                issue(2, IssueStage.ACQUISITION, "ENTRY:1", IssueType.ACQUISITION_LATE, IssueStatus.CLOSED));

        assertExcluded(decision, ExclusionReason.OPEN_ISSUE);
        assertThat(decision.openIssueIds()).containsExactly(4L, 7L, 9L);
        assertThat(decision.closedIssueCount()).isEqualTo(1);
    }

    @Test
    void resolvedAndClosedAttachedIssuesDoNotExclude() {
        Decision decision = decide(facts(),
                issue(1, IssueStage.ACQUISITION, "ENTRY:1", IssueType.ACQUISITION_LATE, IssueStatus.CLOSED),
                issue(2, IssueStage.ACQUISITION, "ENTRY:1", IssueType.NOT_ACQUIRED, IssueStatus.RESOLVED),
                issue(3, IssueStage.AUTHORIZATION, "AUTH:A:REQ", IssueType.AMOUNT_MISMATCH, IssueStatus.CLOSED));

        assertIncluded(decision);
        assertThat(decision.openIssueIds()).isEmpty();
        assertThat(decision.closedIssueCount()).isEqualTo(2);
    }

    @Test
    void raisedVerdictWithoutStoredIssueIsVerdictChanged() {
        // 지급 예정의 수수료가 다른데 저장된 이슈가 없다
        assertExcluded(decide(facts().payout(view("SCHEDULED", NET - 100, FEE + 100))),
                ExclusionReason.VERDICT_CHANGED);
    }

    @Test
    void raisedVerdictWithResolvedIssueIsVerdictChanged() {
        assertExcluded(decide(facts().payout(view("SCHEDULED", NET - 100, FEE + 100)),
                deposit(3, IssueType.FEE_MISMATCH, IssueStatus.RESOLVED, FEE, FEE + 100)),
                ExclusionReason.VERDICT_CHANGED);
    }

    @Test
    void raisedVerdictWithClosedIssueOfDifferentAmountsIsVerdictChanged() {
        Facts facts = facts().payout(view("SCHEDULED", NET - 100, FEE + 100));

        assertExcluded(decide(facts, deposit(3, IssueType.FEE_MISMATCH, IssueStatus.CLOSED, FEE, FEE + 99)),
                ExclusionReason.VERDICT_CHANGED);
        assertExcluded(decide(facts, deposit(3, IssueType.FEE_MISMATCH, IssueStatus.CLOSED, FEE + 1, FEE + 100)),
                ExclusionReason.VERDICT_CHANGED);
        assertExcluded(decide(facts, deposit(3, IssueType.FEE_MISMATCH, IssueStatus.CLOSED, null, FEE + 100)),
                ExclusionReason.VERDICT_CHANGED);
        // 다른 단계·다른 참조의 같은 유형은 그 그룹의 종결이 아니다
        assertExcluded(decide(facts,
                new AttachedIssue(3, IssueStage.ACQUISITION, GROUP_REF, IssueType.FEE_MISMATCH, IssueStatus.CLOSED,
                        FEE, FEE + 100),
                new AttachedIssue(4, IssueStage.DEPOSIT, "PAYOUT:A:G-2", IssueType.FEE_MISMATCH, IssueStatus.CLOSED,
                        FEE, FEE + 100)),
                ExclusionReason.VERDICT_CHANGED);
    }

    @Test
    void raisedVerdictWithClosedIssueOfSameAmountsIsIncluded() {
        // 지급 대상액이 다른 그룹: 발견은 PAYOUT_GROSS_MISMATCH 하나다
        Decision gross = decide(facts().payout(view("SCHEDULED", NET + 100, FEE)),
                deposit(3, IssueType.PAYOUT_GROSS_MISMATCH, IssueStatus.CLOSED, N, N + 100));
        assertIncluded(gross);
        assertThat(gross.closedIssueCount()).isEqualTo(1);

        // 보류 지급: 발견은 PAYOUT_HELD 하나다
        assertIncluded(decide(facts().payout(view("HELD", NET, FEE)),
                deposit(4, IssueType.PAYOUT_HELD, IssueStatus.CLOSED, null, NET)));

        // 발견이 둘이면 둘 다 종결돼야 한다
        Facts both = facts().payout(view("HELD", NET + 100, FEE));
        assertExcluded(decide(both, deposit(4, IssueType.PAYOUT_HELD, IssueStatus.CLOSED, null, NET + 100)),
                ExclusionReason.VERDICT_CHANGED);
        assertIncluded(decide(both, deposit(4, IssueType.PAYOUT_HELD, IssueStatus.CLOSED, null, NET + 100),
                deposit(3, IssueType.PAYOUT_GROSS_MISMATCH, IssueStatus.CLOSED, N, N + 100)));
    }

    @Test
    void depositLayerVerdictsAreNotRechecked() {
        // 지급 예정일이 지났는데 입금이 없어 NOT_DEPOSITED가 발견이어도 마감 조건이 아니다
        assertIncluded(decide(facts().today(5)));
    }
}
