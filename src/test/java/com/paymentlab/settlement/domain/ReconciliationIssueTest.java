package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.shared.money.Money;
import com.paymentlab.support.TestTime;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 이슈의 부호 있는 금액과 차액(설계 3장, 5.7 "넘침"). */
class ReconciliationIssueTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    private static ReconciliationIssue raised(Verdict.Raise verdict) {
        return ReconciliationIssue.raise(IssueStage.ACQUISITION, "ENTRY:1", IssueType.ACQUISITION_AMOUNT_MISMATCH,
                verdict, DAY, TestTime.BASE_TIME);
    }

    private static Verdict.Raise open(Long expected, Long actual) {
        return new Verdict.Raise(IssueStatus.OPEN, expected, actual, null, "A", 1L);
    }

    @Test
    void negativeAmountsAreStoredWithSignedDifference() {
        ReconciliationIssue issue = raised(open(-30_000L, 0L));

        assertThat(issue.expectedAmount()).isEqualTo(-30_000L);
        assertThat(issue.actualAmount()).isZero();
        assertThat(issue.difference()).isEqualTo(30_000L);
    }

    @Test
    void differenceIsNullWhenSubtractionOverflows() {
        ReconciliationIssue issue = raised(open(Long.MIN_VALUE, 1L));

        assertThat(issue.expectedAmount()).isEqualTo(Long.MIN_VALUE);
        assertThat(issue.actualAmount()).isEqualTo(1L);
        assertThat(issue.difference()).isNull();
    }

    @Test
    void existingMoneyCallersProduceSameRowsAsBefore() {
        ReconciliationIssue issue = raised(Verdict.Raise.ofMoney(IssueStatus.OPEN, Money.won(100_000),
                Money.won(110_000), null, "A", 1L));

        assertThat(issue.expectedAmount()).isEqualTo(100_000L);
        assertThat(issue.actualAmount()).isEqualTo(110_000L);
        assertThat(issue.difference()).isEqualTo(10_000L);

        ReconciliationIssue oneSided = raised(Verdict.Raise.ofMoney(IssueStatus.OPEN, null, null, null, "A", 1L));
        assertThat(oneSided.expectedAmount()).isNull();
        assertThat(oneSided.actualAmount()).isNull();
        assertThat(oneSided.difference()).isNull();
    }
}
