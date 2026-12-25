package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.PayoutGroupFacts.PayoutView;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import java.util.EnumMap;
import java.util.Map;

/**
 * 입금 대사의 지급 그룹 판정표(설계 5.7). 평가하지 않은 유형은 결과에 넣지 않는다. 지급 예정이 있으면 대기가 될 수
 * 있는 유형은 항상 평가하고, 건너뛰는 것은 PAYOUT_GROSS_MISMATCH와 FEE_MISMATCH뿐이다.
 */
public final class DepositRules {

    private static final String SCHEDULED = "SCHEDULED";
    private static final String HELD = "HELD";
    private static final String NO_FEE_RULE = "NO_FEE_RULE";
    private static final String AMOUNT_OVERFLOW = "AMOUNT_OVERFLOW";

    /**
     * 판정과 조회 API가 함께 쓰는 값. 구할 수 없는 값은 null이다.
     *
     * @param ourFee 우리 순매입액과 요율이 둘 다 있을 때의 수수료
     * @param payoutGross 결제사 지급 대상액(순액 + 수수료). 지급 예정이 없거나 합이 넘치면 null
     * @param expectedDeposit 예상 입금액. 지급 예정이 없으면 null
     */
    public record GroupAmounts(Long ourNet, Long ourFee, Long payoutGross, Long expectedDeposit,
            Long depositSum) {
    }

    private DepositRules() {
    }

    public static GroupAmounts amounts(PayoutGroupFacts facts) {
        PayoutView payout = facts.payout();
        Long ourFee = facts.ourNet() == null || facts.feeRate() == null
                ? null
                : FeePolicy.feeOf(facts.ourNet(), facts.feeRate());
        return new GroupAmounts(facts.ourNet(), ourFee, payout == null ? null : gross(payout),
                payout == null ? null : expectedDeposit(payout), facts.depositSum());
    }

    public static Map<IssueType, Verdict> judgeGroup(PayoutGroupFacts facts) {
        PayoutView payout = facts.payout();
        Map<IssueType, Verdict> verdicts = new EnumMap<>(IssueType.class);
        if (payout == null) {
            boolean waiting = !facts.payoutFilesLoaded() && !acquisitionOverdue(facts);
            verdicts.put(IssueType.PAYOUT_MISSING,
                    raise(facts, waiting ? IssueStatus.WAITING : IssueStatus.OPEN, null, null, null));
            return verdicts;
        }
        GroupAmounts amounts = amounts(facts);
        verdicts.put(IssueType.PAYOUT_MISSING,
                new Verdict.Clear(SourceRef.of("PAYOUT_ID", payout.recordId())));
        verdicts.put(IssueType.PAYOUT_UNVERIFIED, facts.finalLoaded()
                ? new Verdict.Clear(null)
                : raise(facts, waitingUnless(acquisitionOverdue(facts)), null, null, null));
        // 최종본 전에는 순매입액이 모자랄 수 있으므로 넘침이어도 지급 대상액과 수수료를 비교하지 않는다
        if (facts.finalLoaded()) {
            compare(facts, amounts, verdicts);
        }
        verdicts.put(IssueType.NEGATIVE_PAYOUT, openWithNet(facts, payout.netAmount() < 0));
        verdicts.put(IssueType.PAYOUT_HELD, openWithNet(facts, HELD.equals(payout.status())));
        judgeDeposit(facts, amounts.expectedDeposit(), verdicts);
        return verdicts;
    }

    /** 지급 대상액이 다르면 수수료의 기준이 흔들리므로 수수료는 같을 때만 비교한다. */
    private static void compare(PayoutGroupFacts facts, GroupAmounts amounts, Map<IssueType, Verdict> verdicts) {
        Long ourNet = amounts.ourNet();
        Long gross = amounts.payoutGross();
        if (ourNet == null || gross == null) {
            verdicts.put(IssueType.PAYOUT_GROSS_MISMATCH,
                    raise(facts, IssueStatus.OPEN, ourNet, gross, AMOUNT_OVERFLOW));
            return;
        }
        boolean sameGross = ourNet.equals(gross);
        verdicts.put(IssueType.PAYOUT_GROSS_MISMATCH, sameGross
                ? new Verdict.Clear(null)
                : raise(facts, IssueStatus.OPEN, ourNet, gross, null));
        if (sameGross) {
            verdicts.put(IssueType.FEE_MISMATCH, fee(facts, amounts.ourFee()));
        }
    }

    /** 요율이 없으면 조용히 건너뛰지 않고 불일치로 올린다. */
    private static Verdict fee(PayoutGroupFacts facts, Long ourFee) {
        long payoutFee = facts.payout().feeAmount();
        if (ourFee == null) {
            return raise(facts, IssueStatus.OPEN, null, payoutFee, NO_FEE_RULE);
        }
        return ourFee == payoutFee
                ? new Verdict.Clear(null)
                : raise(facts, IssueStatus.OPEN, ourFee, payoutFee,
                        "policyVersion=" + facts.policyVersion() + ";feeRate=" + facts.feeRate().toPlainString());
    }

    private static void judgeDeposit(PayoutGroupFacts facts, long expected, Map<IssueType, Verdict> verdicts) {
        Long sum = facts.depositSum();
        verdicts.put(IssueType.NOT_DEPOSITED, new Verdict.Clear(null));
        verdicts.put(IssueType.DEPOSIT_SHORT, new Verdict.Clear(null));
        verdicts.put(IssueType.DEPOSIT_OVER, new Verdict.Clear(null));
        if (sum == null) {
            // 넘친 합계는 어떤 예상 입금액보다도 크다
            verdicts.put(IssueType.DEPOSIT_OVER,
                    raise(facts, IssueStatus.OPEN, expected, null, AMOUNT_OVERFLOW));
        } else if (sum > expected) {
            verdicts.put(IssueType.DEPOSIT_OVER, raise(facts, IssueStatus.OPEN, expected, sum, null));
        } else if (sum < expected) {
            IssueType type = sum == 0 ? IssueType.NOT_DEPOSITED : IssueType.DEPOSIT_SHORT;
            boolean overdue = facts.today().isAfter(facts.payout().expectedDate());
            verdicts.put(type, raise(facts, waitingUnless(overdue), expected, sum, null));
        }
    }

    /** 지급 예정·최종본을 기다리는 기한은 가장 이른 매입 영업일부터 잰다. */
    private static boolean acquisitionOverdue(PayoutGroupFacts facts) {
        return facts.today().isAfter(facts.earliestAcquisitionDate().plusDays(facts.pendingDueDays()));
    }

    private static Long gross(PayoutView payout) {
        try {
            return Math.addExact(payout.netAmount(), payout.feeAmount());
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    /** 보류이거나 순액이 0 이하인 지급은 들어올 돈이 없다. */
    private static long expectedDeposit(PayoutView payout) {
        return SCHEDULED.equals(payout.status()) && payout.netAmount() > 0 ? payout.netAmount() : 0;
    }

    private static IssueStatus waitingUnless(boolean overdue) {
        return overdue ? IssueStatus.OPEN : IssueStatus.WAITING;
    }

    private static Verdict openWithNet(PayoutGroupFacts facts, boolean condition) {
        return condition
                ? raise(facts, IssueStatus.OPEN, null, facts.payout().netAmount(), null)
                : new Verdict.Clear(null);
    }

    /** 그룹 단위 이슈에는 결제 ID가 없다. */
    private static Verdict.Raise raise(PayoutGroupFacts facts, IssueStatus status, Long expected, Long actual,
            String detail) {
        return new Verdict.Raise(status, expected, actual, detail, facts.key().provider(), null);
    }
}
