package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import com.paymentlab.support.TestTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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

    private static final Instant LATER = TestTime.BASE_TIME.plusSeconds(3_600);

    private static Verdict.Raise verdict(IssueStatus status, Long expected, Long actual, String detail) {
        return new Verdict.Raise(status, expected, actual, detail, "A", 1L);
    }

    private static ReconciliationIssue closed(Long expected, Long actual) {
        ReconciliationIssue issue = raised(verdict(IssueStatus.OPEN, expected, actual, "처음"));
        issue.closeManually("CLOSURE:1", TestTime.BASE_TIME);
        return issue;
    }

    @Test
    void closeManuallyKeepsAmountsAndRecordsClosureRef() {
        ReconciliationIssue issue = raised(verdict(IssueStatus.OPEN, 100L, 90L, "차이"));

        issue.closeManually("CLOSURE:7", LATER);

        assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
        assertThat(issue.status().isUnresolved()).isFalse();
        assertThat(issue.resolvedAt()).isEqualTo(LATER);
        assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:7");
        assertThat(issue.expectedAmount()).isEqualTo(100L);
        assertThat(issue.actualAmount()).isEqualTo(90L);
        assertThat(issue.difference()).isEqualTo(-10L);
        assertThat(issue.detail()).isEqualTo("차이");
        assertThat(issue.lastSeenAt()).isEqualTo(TestTime.BASE_TIME);
    }

    @Test
    void closeManuallyRejectsWaitingResolvedAndClosed() {
        ReconciliationIssue waiting = raised(verdict(IssueStatus.WAITING, 100L, 90L, null));
        ReconciliationIssue resolved = raised(verdict(IssueStatus.OPEN, 100L, 90L, null));
        resolved.resolve("TX:1", TestTime.BASE_TIME);

        for (ReconciliationIssue issue : List.of(waiting, resolved, closed(100L, 90L))) {
            IssueStatus status = issue.status();
            String ref = issue.resolutionRef();

            assertThatThrownBy(() -> issue.closeManually("CLOSURE:2", LATER))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(issue.status()).isEqualTo(status);
            assertThat(issue.resolutionRef()).isEqualTo(ref);
        }
        assertThat(IssueStatus.unresolved()).containsExactlyInAnyOrder(IssueStatus.WAITING, IssueStatus.OPEN);
    }

    @Test
    void closedIssueIgnoresClear() {
        ReconciliationIssue issue = closed(100L, 90L);

        issue.resolve("TX:1", LATER);

        assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
        assertThat(issue.resolvedAt()).isEqualTo(TestTime.BASE_TIME);
        assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:1");
    }

    @Test
    void closedIssueStaysClosedOnSameAmountsAndOnlyMovesLastSeen() {
        ReconciliationIssue amounts = closed(100L, 90L);
        ReconciliationIssue empty = closed(null, null);

        amounts.observe(new Verdict.Raise(IssueStatus.WAITING, 100L, 90L, "다시", "B", 2L), LATER);
        empty.observe(verdict(IssueStatus.OPEN, null, null, "다시"), LATER);

        for (ReconciliationIssue issue : List.of(amounts, empty)) {
            assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
            assertThat(issue.detail()).isEqualTo("처음");
            assertThat(issue.provider()).isEqualTo("A");
            assertThat(issue.paymentId()).isEqualTo(1L);
            assertThat(issue.resolvedAt()).isEqualTo(TestTime.BASE_TIME);
            assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:1");
            assertThat(issue.lastSeenAt()).isEqualTo(LATER);
        }
    }

    @Test
    void closedIssueReopensOnDifferentAmounts() {
        for (Long[] amounts : new Long[][] {{100L, 80L}, {110L, 90L}, {null, 90L}, {100L, null}}) {
            ReconciliationIssue issue = closed(100L, 90L);

            issue.observe(verdict(IssueStatus.WAITING, amounts[0], amounts[1], "다시"), LATER);

            assertThat(issue.status()).isEqualTo(IssueStatus.WAITING);
            assertThat(issue.expectedAmount()).isEqualTo(amounts[0]);
            assertThat(issue.actualAmount()).isEqualTo(amounts[1]);
            assertThat(issue.detail()).isEqualTo("다시");
            assertThat(issue.resolvedAt()).isNull();
            assertThat(issue.resolutionRef()).isNull();
            assertThat(issue.firstSeenAt()).isEqualTo(TestTime.BASE_TIME);
            assertThat(issue.lastSeenAt()).isEqualTo(LATER);
        }
    }

    private static final Instant T0 = TestTime.BASE_TIME;
    private static final Instant T1 = LATER;
    private static final Instant T2 = LATER.plusSeconds(3_600);

    private static ReconciliationIssue raisedAs(IssueStatus status) {
        return raised(verdict(status, 100L, 90L, null));
    }

    @Test
    void openedAtIsSetOnlyWhenRaisedOpen() {
        // DB 정밀도(마이크로초)로 잘라 남기는지도 함께 본다
        ReconciliationIssue open = ReconciliationIssue.raise(IssueStage.ACQUISITION, "ENTRY:1",
                IssueType.ACQUISITION_AMOUNT_MISMATCH, open(100L, 90L), DAY, T0.plusNanos(1_999));

        assertThat(open.openedAt()).isEqualTo(T0.plusNanos(1_000));
        assertThat(raisedAs(IssueStatus.WAITING).openedAt()).isNull();
    }

    @Test
    void waitingToOpenSetsOpenedAt() {
        ReconciliationIssue issue = raisedAs(IssueStatus.WAITING);

        issue.observe(verdict(IssueStatus.OPEN, 100L, 90L, null), T1);

        assertThat(issue.openedAt()).isEqualTo(T1);
        assertThat(issue.firstSeenAt()).isEqualTo(T0);
    }

    @Test
    void stayingOpenKeepsOpenedAt() {
        ReconciliationIssue issue = raisedAs(IssueStatus.OPEN);

        issue.observe(verdict(IssueStatus.OPEN, 100L, 80L, null), T1);

        assertThat(issue.openedAt()).isEqualTo(T0);
        assertThat(issue.actualAmount()).isEqualTo(80L);
    }

    @Test
    void resolvedAndClosedKeepOpenedAtAndReopenResets() {
        ReconciliationIssue resolved = raisedAs(IssueStatus.OPEN);
        resolved.resolve("TX:1", T1);
        assertThat(resolved.openedAt()).isEqualTo(T0);

        resolved.observe(verdict(IssueStatus.OPEN, 100L, 90L, null), T2);
        assertThat(resolved.openedAt()).isEqualTo(T2);

        ReconciliationIssue manual = raisedAs(IssueStatus.OPEN);
        manual.closeManually("CLOSURE:1", T1);
        assertThat(manual.openedAt()).isEqualTo(T0);

        manual.observe(verdict(IssueStatus.OPEN, 100L, 80L, null), T2);
        assertThat(manual.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(manual.openedAt()).isEqualTo(T2);
    }

    @Test
    void backToWaitingClears() {
        ReconciliationIssue open = raisedAs(IssueStatus.OPEN);
        ReconciliationIssue resolved = raisedAs(IssueStatus.OPEN);
        resolved.resolve("TX:1", T1);

        for (ReconciliationIssue issue : List.of(open, resolved)) {
            assertThat(issue.openedAt()).isEqualTo(T0);

            issue.observe(verdict(IssueStatus.WAITING, 100L, 90L, null), T2);

            assertThat(issue.openedAt()).isNull();
        }
    }

    @Test
    void closedWithSameAmountsKeepsOpenedAt() {
        ReconciliationIssue issue = raisedAs(IssueStatus.OPEN);
        issue.closeManually("CLOSURE:1", T1);

        issue.observe(verdict(IssueStatus.OPEN, 100L, 90L, null), T2);

        assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
        assertThat(issue.lastSeenAt()).isEqualTo(T2);
        assertThat(issue.openedAt()).isEqualTo(T0);
    }

    @Test
    void waitingResolvedDirectlyHasNoOpenedAt() {
        ReconciliationIssue issue = raisedAs(IssueStatus.WAITING);

        issue.resolve("TX:1", T1);

        assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(issue.openedAt()).isNull();
    }
}
