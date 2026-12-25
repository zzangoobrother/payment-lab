package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.DepositRules.GroupAmounts;
import com.paymentlab.settlement.application.PayoutGroupFacts.PayoutView;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.Verdict;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 지급 그룹의 입금 대사 판정표(설계 5.7). 기준 사실은 PDF 예시(순매입 210,000원, 요율 0.015)다. */
class DepositRulesTest {

    /** 매입 영업일 D. 지급 예정일은 D+2, pending-due-days는 1이다. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long RECORD_ID = 5L;
    private static final long N = 210_000;
    private static final long FEE = 3_150;
    private static final long NET = 206_850;
    /** DB의 DECIMAL(7,6)과 같은 scale 6. */
    private static final BigDecimal RATE = new BigDecimal("0.015000");
    private static final Verdict CLEAR = new Verdict.Clear(null);
    private static final Verdict PAYOUT_FOUND = new Verdict.Clear("PAYOUT_ID:5");

    /** 기준 사실에서 바꿀 값만 적는다. */
    private static final class Facts {
        private PayoutView payout = view("SCHEDULED", NET, FEE);
        private boolean payoutFilesLoaded = true;
        private boolean finalLoaded = true;
        private Long ourNet = N;
        private BigDecimal feeRate = RATE;
        private Long depositSum = 0L;
        private LocalDate today = DAY.plusDays(1);

        private Facts payout(PayoutView value) {
            payout = value;
            return this;
        }

        private Facts payoutFilesLoaded(boolean value) {
            payoutFilesLoaded = value;
            return this;
        }

        private Facts finalLoaded(boolean value) {
            finalLoaded = value;
            return this;
        }

        private Facts ourNet(Long value) {
            ourNet = value;
            return this;
        }

        private Facts feeRate(BigDecimal value) {
            feeRate = value;
            return this;
        }

        private Facts depositSum(Long value) {
            depositSum = value;
            return this;
        }

        private Facts today(int daysAfter) {
            today = DAY.plusDays(daysAfter);
            return this;
        }

        private PayoutGroupFacts build() {
            return new PayoutGroupFacts(new PayoutGroupKey("A", "G-1"), payout, DAY, payoutFilesLoaded,
                    finalLoaded, ourNet, "1", feeRate, depositSum, today, 1);
        }

        private Map<IssueType, Verdict> judge() {
            return DepositRules.judgeGroup(build());
        }
    }

    private static Facts facts() {
        return new Facts();
    }

    private static PayoutView view(String status, long netAmount, long feeAmount) {
        return new PayoutView(RECORD_ID, status, netAmount, feeAmount, DAY.plusDays(2));
    }

    private static Verdict raise(IssueStatus status, Long expected, Long actual, String detail) {
        return new Verdict.Raise(status, expected, actual, detail, "A", null);
    }

    private static Verdict open(Long expected, Long actual) {
        return raise(IssueStatus.OPEN, expected, actual, null);
    }

    private static Verdict waiting(Long expected, Long actual) {
        return raise(IssueStatus.WAITING, expected, actual, null);
    }

    /** 결과에 있는 유형 가운데 해소가 아닌 것. */
    private static List<IssueType> raised(Map<IssueType, Verdict> verdicts) {
        return verdicts.entrySet().stream().filter(entry -> entry.getValue() instanceof Verdict.Raise)
                .map(Map.Entry::getKey).toList();
    }

    @Test
    void pdfExampleBeforeDepositIsOnlyNotDepositedWaiting() {
        Map<IssueType, Verdict> verdicts = facts().judge();

        assertThat(verdicts).containsOnlyKeys(IssueType.PAYOUT_MISSING, IssueType.PAYOUT_UNVERIFIED,
                IssueType.PAYOUT_GROSS_MISMATCH, IssueType.FEE_MISMATCH, IssueType.NEGATIVE_PAYOUT,
                IssueType.PAYOUT_HELD, IssueType.NOT_DEPOSITED, IssueType.DEPOSIT_SHORT, IssueType.DEPOSIT_OVER);
        assertThat(raised(verdicts)).containsExactly(IssueType.NOT_DEPOSITED);
        assertThat(verdicts.get(IssueType.NOT_DEPOSITED)).isEqualTo(waiting(NET, 0L));
        assertThat(verdicts.get(IssueType.PAYOUT_MISSING)).isEqualTo(PAYOUT_FOUND);
    }

    @Test
    void notDepositedOpensAfterExpectedDate() {
        assertThat(facts().today(2).judge().get(IssueType.NOT_DEPOSITED)).isEqualTo(waiting(NET, 0L));
        assertThat(facts().today(3).judge().get(IssueType.NOT_DEPOSITED)).isEqualTo(open(NET, 0L));
    }

    @Test
    void shortDepositWaitsUntilExpectedDateThenOpensWithMinus100() {
        Map<IssueType, Verdict> onDueDate = facts().depositSum(206_750L).today(2).judge();

        assertThat(onDueDate.get(IssueType.DEPOSIT_SHORT)).isEqualTo(waiting(NET, 206_750L));
        assertThat(onDueDate.get(IssueType.NOT_DEPOSITED)).isEqualTo(CLEAR);

        Map<IssueType, Verdict> nextDay = facts().depositSum(206_750L).today(3).judge();

        assertThat(nextDay.get(IssueType.DEPOSIT_SHORT)).isEqualTo(open(NET, 206_750L));
        assertThat(raised(nextDay)).containsExactly(IssueType.DEPOSIT_SHORT);
    }

    @Test
    void fullDepositClearsAllDepositTypes() {
        Map<IssueType, Verdict> verdicts = facts().depositSum(NET).today(3).judge();

        assertThat(raised(verdicts)).isEmpty();
        assertThat(verdicts).containsEntry(IssueType.NOT_DEPOSITED, CLEAR)
                .containsEntry(IssueType.DEPOSIT_SHORT, CLEAR).containsEntry(IssueType.DEPOSIT_OVER, CLEAR);
    }

    @Test
    void overDepositIsOpenRegardlessOfDate() {
        for (int day : new int[] {1, 3}) {
            Map<IssueType, Verdict> verdicts = facts().depositSum(NET + 100).today(day).judge();

            assertThat(raised(verdicts)).containsExactly(IssueType.DEPOSIT_OVER);
            assertThat(verdicts.get(IssueType.DEPOSIT_OVER)).isEqualTo(open(NET, NET + 100));
        }
    }

    @Test
    void missingPayoutWaitsThenOpens() {
        Facts missing = facts().payout(null).payoutFilesLoaded(false);

        assertThat(missing.judge()).containsExactly(Map.entry(IssueType.PAYOUT_MISSING, waiting(null, null)));
        assertThat(missing.today(2).judge())
                .containsExactly(Map.entry(IssueType.PAYOUT_MISSING, open(null, null)));
        assertThat(facts().payout(null).judge())
                .containsExactly(Map.entry(IssueType.PAYOUT_MISSING, open(null, null)));
    }

    @Test
    void unverifiedSkipsGrossAndFeeButEvaluatesDeposit() {
        Map<IssueType, Verdict> verdicts = facts().finalLoaded(false).ourNet(100_000L).judge();

        assertThat(verdicts.get(IssueType.PAYOUT_UNVERIFIED)).isEqualTo(waiting(null, null));
        assertThat(verdicts).doesNotContainKeys(IssueType.PAYOUT_GROSS_MISMATCH, IssueType.FEE_MISMATCH);
        assertThat(verdicts.get(IssueType.NOT_DEPOSITED)).isEqualTo(waiting(NET, 0L));
        assertThat(facts().finalLoaded(false).today(2).judge().get(IssueType.PAYOUT_UNVERIFIED))
                .isEqualTo(open(null, null));
    }

    @Test
    void grossMismatchSkipsFee() {
        Map<IssueType, Verdict> verdicts = facts().payout(view("SCHEDULED", 196_850, FEE)).judge();

        assertThat(verdicts.get(IssueType.PAYOUT_GROSS_MISMATCH)).isEqualTo(open(N, 200_000L));
        assertThat(verdicts).doesNotContainKey(IssueType.FEE_MISMATCH);
    }

    @Test
    void feeMismatchWhenGrossEqual() {
        Map<IssueType, Verdict> verdicts = facts().payout(view("SCHEDULED", 206_750, 3_250)).judge();

        assertThat(verdicts.get(IssueType.PAYOUT_GROSS_MISMATCH)).isEqualTo(CLEAR);
        assertThat(verdicts.get(IssueType.FEE_MISMATCH))
                .isEqualTo(raise(IssueStatus.OPEN, FEE, 3_250L, "policyVersion=1;feeRate=0.015000"));
    }

    @Test
    void missingFeeRuleIsFeeMismatchWithoutExpected() {
        assertThat(facts().feeRate(null).judge().get(IssueType.FEE_MISMATCH))
                .isEqualTo(raise(IssueStatus.OPEN, null, FEE, "NO_FEE_RULE"));
    }

    @Test
    void heldPayoutExpectsNoDeposit() {
        Facts held = facts().payout(view("HELD", NET, FEE)).today(3);
        Map<IssueType, Verdict> verdicts = held.judge();

        assertThat(raised(verdicts)).containsExactly(IssueType.PAYOUT_HELD);
        assertThat(verdicts.get(IssueType.PAYOUT_HELD)).isEqualTo(open(null, NET));
        assertThat(verdicts.get(IssueType.NOT_DEPOSITED)).isEqualTo(CLEAR);
        assertThat(held.depositSum(NET).judge().get(IssueType.DEPOSIT_OVER)).isEqualTo(open(0L, NET));
    }

    @Test
    void negativePayoutExpectsNoDeposit() {
        Map<IssueType, Verdict> verdicts = facts().ourNet(-30_000L)
                .payout(view("SCHEDULED", -30_000, 0)).today(3).judge();

        assertThat(raised(verdicts)).containsExactly(IssueType.NEGATIVE_PAYOUT);
        assertThat(verdicts.get(IssueType.NEGATIVE_PAYOUT)).isEqualTo(open(null, -30_000L));
        assertThat(verdicts).containsEntry(IssueType.PAYOUT_GROSS_MISMATCH, CLEAR)
                .containsEntry(IssueType.FEE_MISMATCH, CLEAR).containsEntry(IssueType.NOT_DEPOSITED, CLEAR);
    }

    @Test
    void zeroNetGroupHasNoIssues() {
        assertThat(raised(facts().ourNet(0L).payout(view("SCHEDULED", 0, 0)).today(3).judge())).isEmpty();
    }

    @Test
    void everyWaitingCapableTypeIsAlwaysPresentWhenPayoutExists() {
        for (PayoutView payout : List.of(view("SCHEDULED", NET, FEE), view("HELD", NET, FEE),
                view("SCHEDULED", -30_000, 0))) {
            for (boolean finalLoaded : new boolean[] {true, false}) {
                for (Long depositSum : new Long[] {0L, 100L, null}) {
                    assertThat(facts().payout(payout).finalLoaded(finalLoaded).depositSum(depositSum).judge())
                            .containsKeys(IssueType.PAYOUT_MISSING, IssueType.PAYOUT_UNVERIFIED,
                                    IssueType.NOT_DEPOSITED, IssueType.DEPOSIT_SHORT);
                }
            }
        }
    }

    @Test
    void overflowedOurNetIsGrossMismatchWithoutExpected() {
        Map<IssueType, Verdict> verdicts = facts().ourNet(null).judge();

        assertThat(verdicts.get(IssueType.PAYOUT_GROSS_MISMATCH))
                .isEqualTo(raise(IssueStatus.OPEN, null, N, "AMOUNT_OVERFLOW"));
        assertThat(verdicts).doesNotContainKey(IssueType.FEE_MISMATCH);
        assertThat(verdicts.get(IssueType.NOT_DEPOSITED)).isEqualTo(waiting(NET, 0L));
    }

    @Test
    void overflowedPayoutGrossIsGrossMismatchWithoutActual() {
        Map<IssueType, Verdict> verdicts = facts().payout(view("SCHEDULED", Long.MAX_VALUE, 1)).judge();

        assertThat(verdicts.get(IssueType.PAYOUT_GROSS_MISMATCH))
                .isEqualTo(raise(IssueStatus.OPEN, N, null, "AMOUNT_OVERFLOW"));
        assertThat(verdicts).doesNotContainKey(IssueType.FEE_MISMATCH);
    }

    @Test
    void overflowedDepositSumIsDepositOverWithoutActual() {
        Map<IssueType, Verdict> verdicts = facts().depositSum(null).today(3).judge();

        assertThat(verdicts.get(IssueType.DEPOSIT_OVER))
                .isEqualTo(raise(IssueStatus.OPEN, NET, null, "AMOUNT_OVERFLOW"));
        assertThat(verdicts).containsEntry(IssueType.NOT_DEPOSITED, CLEAR)
                .containsEntry(IssueType.DEPOSIT_SHORT, CLEAR);
    }

    @Test
    void overflowBeforeFinalFileSkipsGrossButStillJudgesDeposit() {
        for (Facts overflowed : List.of(facts().ourNet(null),
                facts().payout(view("SCHEDULED", Long.MAX_VALUE, 1)))) {
            Map<IssueType, Verdict> verdicts = overflowed.finalLoaded(false).depositSum(null).judge();

            assertThat(verdicts).doesNotContainKeys(IssueType.PAYOUT_GROSS_MISMATCH, IssueType.FEE_MISMATCH);
            assertThat(verdicts.get(IssueType.PAYOUT_UNVERIFIED)).isEqualTo(waiting(null, null));
            assertThat(raised(verdicts)).contains(IssueType.DEPOSIT_OVER);
        }
    }

    @Test
    void amountsExposeTheFiveValues() {
        assertThat(DepositRules.amounts(facts().depositSum(100L).build()))
                .isEqualTo(new GroupAmounts(N, FEE, N, NET, 100L));
        assertThat(DepositRules.amounts(facts().payout(null).build()))
                .isEqualTo(new GroupAmounts(N, FEE, null, null, 0L));
        assertThat(DepositRules.amounts(facts().ourNet(null).depositSum(null).build()))
                .isEqualTo(new GroupAmounts(null, null, N, NET, null));
        assertThat(DepositRules.amounts(facts().feeRate(null)
                .payout(view("SCHEDULED", Long.MAX_VALUE, 1)).build()))
                .isEqualTo(new GroupAmounts(N, null, null, Long.MAX_VALUE, 0L));
        assertThat(DepositRules.amounts(facts().payout(view("HELD", NET, FEE)).build()).expectedDeposit())
                .isZero();
        assertThat(DepositRules.amounts(facts().payout(view("SCHEDULED", -1, 0)).build()).expectedDeposit())
                .isZero();
    }
}
