package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.AuthorizationFacts.ExternalTx;
import com.paymentlab.settlement.application.AuthorizationFacts.InternalAttempt;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 승인 대사 판정표(설계 5.7). 표의 행마다 테스트 하나다. 대기 기한은 1일이다. */
class AuthorizationRulesTest {

    private static final LocalDate D = LocalDate.of(2026, 12, 16);
    private static final long PAYMENT_ID = 7;
    private static final long ENTRY_ID = 11;
    private static final AuthKey AUTH = new AuthKey("A", "AUTH", "R-1");
    private static final AuthKey CANCEL = new AuthKey("A", "CANCEL", "C-1");

    private static ExternalTx external(long recordId, String extTxId, long amount) {
        return new ExternalTx(recordId, extTxId, Money.won(amount), null, D);
    }

    private static ExternalTx externalOn(long recordId, String extTxId, LocalDate date) {
        return new ExternalTx(recordId, extTxId, Money.won(100), null, date);
    }

    /** 원장이 있는 SUCCEEDED 시도. 승인은 authorizationExtTxId가 자기 값이다. */
    private static InternalAttempt booked(LocalDate attemptDate, LocalDate entryDate) {
        return new InternalAttempt(PAYMENT_ID, "SUCCEEDED", Money.won(100), "T-1", "T-1", ENTRY_ID, attemptDate,
                entryDate);
    }

    private static InternalAttempt unbooked(String status) {
        return new InternalAttempt(PAYMENT_ID, status, Money.won(100), null, null, null, D, null);
    }

    private static Map<IssueType, Verdict> judge(AuthKey key, InternalAttempt attempt, List<LocalDate> missing,
            LocalDate today, ExternalTx... external) {
        return AuthorizationRules.judge(
                new AuthorizationFacts(key, Arrays.asList(external), attempt, missing, today, 1));
    }

    private static Verdict.Raise raised(Map<IssueType, Verdict> verdicts, IssueType type) {
        assertThat(verdicts.get(type)).isInstanceOf(Verdict.Raise.class);
        return (Verdict.Raise) verdicts.get(type);
    }

    private static Verdict.Raise open(Long expected, Long actual, String detail, Long paymentId) {
        return new Verdict.Raise(IssueStatus.OPEN, expected == null ? null : Money.won(expected),
                actual == null ? null : Money.won(actual), detail, "A", paymentId);
    }

    @Test
    void matchedPairClearsEverything() {
        Map<IssueType, Verdict> verdicts = judge(AUTH, booked(D, D), List.of(), D.plusDays(1),
                external(3, "T-1", 100));

        assertThat(verdicts).containsOnly(
                Map.entry(IssueType.DUPLICATE_EXTERNAL, new Verdict.Clear(null)),
                Map.entry(IssueType.EXTERNAL_MISSING, new Verdict.Clear("TXREC:3")),
                Map.entry(IssueType.INTERNAL_MISSING, new Verdict.Clear("ENTRY:11")),
                Map.entry(IssueType.AMOUNT_MISMATCH, new Verdict.Clear(null)),
                Map.entry(IssueType.EXTERNAL_ID_MISMATCH, new Verdict.Clear(null)));
    }

    @Test
    void amountDifferenceRaisesAmountMismatchWithDifference() {
        Map<IssueType, Verdict> verdicts = judge(AUTH, booked(D, D), List.of(), D, external(3, "T-1", 130));

        assertThat(raised(verdicts, IssueType.AMOUNT_MISMATCH)).isEqualTo(open(100L, 130L, null, PAYMENT_ID));
        assertThat(verdicts.get(IssueType.EXTERNAL_ID_MISMATCH)).isEqualTo(new Verdict.Clear(null));
    }

    @Test
    void externalIdOrOriginalIdDifferenceRaisesIdMismatch() {
        InternalAttempt cancel = new InternalAttempt(PAYMENT_ID, "SUCCEEDED", Money.won(100), "C-T", "T-1", ENTRY_ID,
                D, D);

        assertThat(raised(judge(AUTH, booked(D, D), List.of(), D, external(3, "T-X", 100)),
                IssueType.EXTERNAL_ID_MISMATCH)).isEqualTo(open(null, null, null, PAYMENT_ID));
        assertThat(raised(judge(CANCEL, cancel, List.of(), D,
                new ExternalTx(3, "C-T", Money.won(100), "T-X", D)), IssueType.EXTERNAL_ID_MISMATCH))
                .isEqualTo(open(null, null, null, PAYMENT_ID));
        assertThat(judge(CANCEL, cancel, List.of(), D, new ExternalTx(3, "C-T", Money.won(100), "T-1", D))
                .get(IssueType.EXTERNAL_ID_MISMATCH)).isEqualTo(new Verdict.Clear(null));
    }

    @Test
    void pendingAttemptIsWaitingUntilDueThenOpen() {
        for (String status : List.of("SENDING", "UNKNOWN")) {
            Verdict.Raise waiting = raised(judge(AUTH, unbooked(status), List.of(), D.plusDays(1),
                    external(3, "T-1", 100)), IssueType.INTERNAL_MISSING);
            assertThat(waiting).isEqualTo(
                    new Verdict.Raise(IssueStatus.WAITING, null, null, status, "A", PAYMENT_ID));

            assertThat(raised(judge(AUTH, unbooked(status), List.of(), D.plusDays(2), external(3, "T-1", 100)),
                    IssueType.INTERNAL_MISSING)).isEqualTo(open(null, null, status, PAYMENT_ID));
        }
    }

    @Test
    void finalFailedAttemptOrNoAttemptIsOpen() {
        for (String status : List.of("REJECTED", "NOT_SENT", "SUCCEEDED")) {
            assertThat(raised(judge(AUTH, unbooked(status), List.of(), D, external(3, "T-1", 100)),
                    IssueType.INTERNAL_MISSING)).isEqualTo(open(null, null, status, PAYMENT_ID));
        }
        Map<IssueType, Verdict> noAttempt = judge(AUTH, null, List.of(), D, external(3, "T-1", 100));

        assertThat(raised(noAttempt, IssueType.INTERNAL_MISSING)).isEqualTo(open(null, null, "NO_ATTEMPT", null));
        assertThat(noAttempt).doesNotContainKeys(IssueType.AMOUNT_MISMATCH, IssueType.EXTERNAL_ID_MISMATCH);
        assertThat(noAttempt.get(IssueType.EXTERNAL_MISSING)).isEqualTo(new Verdict.Clear("TXREC:3"));
    }

    @Test
    void missingExternalIsWaitingWhileAnyFileInRangeIsMissingAndNotDue() {
        // 시도는 D, 원장은 D+1. 기한은 원장 영업일 기준이라 D+2까지다
        Map<IssueType, Verdict> verdicts = judge(AUTH, booked(D, D.plusDays(1)), List.of(D), D.plusDays(2));

        assertThat(raised(verdicts, IssueType.EXTERNAL_MISSING))
                .isEqualTo(new Verdict.Raise(IssueStatus.WAITING, null, null, null, "A", PAYMENT_ID));
        assertThat(verdicts.get(IssueType.INTERNAL_MISSING)).isEqualTo(new Verdict.Clear("ENTRY:11"));
        assertThat(verdicts).doesNotContainKeys(IssueType.AMOUNT_MISMATCH, IssueType.EXTERNAL_ID_MISMATCH);
    }

    @Test
    void missingExternalIsOpenWhenAllFilesLoadedOrDue() {
        assertThat(raised(judge(AUTH, booked(D, D), List.of(), D.plusDays(1)), IssueType.EXTERNAL_MISSING))
                .isEqualTo(open(null, null, null, PAYMENT_ID));
        assertThat(raised(judge(AUTH, booked(D, D), List.of(D), D.plusDays(2)), IssueType.EXTERNAL_MISSING))
                .isEqualTo(open(null, null, null, PAYMENT_ID));
        // 외부 기록도 원장도 없으면 어느 쪽 누락도 아니다
        Map<IssueType, Verdict> nothing = judge(AUTH, unbooked("REJECTED"), List.of(), D);
        assertThat(nothing.get(IssueType.EXTERNAL_MISSING)).isEqualTo(new Verdict.Clear(null));
        assertThat(nothing.get(IssueType.INTERNAL_MISSING)).isEqualTo(new Verdict.Clear(null));
        assertThat(nothing.get(IssueType.DUPLICATE_EXTERNAL)).isEqualTo(new Verdict.Clear(null));
    }

    @Test
    void duplicateSkipsAmountAndIdButEvaluatesPresence() {
        Map<IssueType, Verdict> verdicts = judge(AUTH, booked(D, D), List.of(), D,
                external(5, "T-2", 130), external(3, "T-1", 100));

        assertThat(raised(verdicts, IssueType.DUPLICATE_EXTERNAL)).isEqualTo(open(null, null, null, PAYMENT_ID));
        assertThat(verdicts).doesNotContainKeys(IssueType.AMOUNT_MISMATCH, IssueType.EXTERNAL_ID_MISMATCH);
        // 가장 먼저 적재된 행이 해소 근거다
        assertThat(verdicts.get(IssueType.EXTERNAL_MISSING)).isEqualTo(new Verdict.Clear("TXREC:3"));
        assertThat(verdicts.get(IssueType.INTERNAL_MISSING)).isEqualTo(new Verdict.Clear("ENTRY:11"));
    }

    @Test
    void duplicateAcrossDaysUsesEarliestDateForDue() {
        Map<IssueType, Verdict> verdicts = judge(AUTH, unbooked("UNKNOWN"), List.of(), D.plusDays(2),
                externalOn(3, "T-2", D.plusDays(1)), externalOn(5, "T-1", D));

        assertThat(raised(verdicts, IssueType.INTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(raised(verdicts, IssueType.DUPLICATE_EXTERNAL).status()).isEqualTo(IssueStatus.OPEN);
    }
}
