package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.AcquisitionFacts.RequestView;
import com.paymentlab.settlement.application.AcquisitionFacts.ResultView;
import com.paymentlab.settlement.application.AcquisitionRules.Exclusion;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 매입 대사 판정표(설계 5.7). 테스트 하나가 표의 한 행이다. */
class AcquisitionRulesTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long ENTRY_ID = 7L;
    private static final long FULL_CANCEL_ENTRY_ID = 9L;
    private static final long AMOUNT = 80_000;
    private static final String ORIGINAL = "AUTH-1";
    private static final String OTHER_ORIGINAL = "AUTH-2";

    private static RequestView request(AcquisitionRequestStatus status) {
        boolean sent = status == AcquisitionRequestStatus.ACCEPTED || status == AcquisitionRequestStatus.UNKNOWN;
        return new RequestView(AcquisitionKind.PURCHASE, status, null, Money.won(AMOUNT), sent,
                status == AcquisitionRequestStatus.CREATED);
    }

    private static RequestView rejected(String rejectCode) {
        return new RequestView(AcquisitionKind.PURCHASE, AcquisitionRequestStatus.REJECTED, rejectCode,
                Money.won(AMOUNT), false, false);
    }

    private static ResultView result(long recordId, String kind, long amount, String status, LocalDate date,
            boolean preceded) {
        return new ResultView(recordId, "X-" + recordId, kind, Money.won(amount), status, date, preceded, ORIGINAL,
                "G-1");
    }

    /** 원승인 ID만 바꾼 결과. */
    private static ResultView withOriginal(ResultView result, String originalExtTxId) {
        return new ResultView(result.recordId(), result.externalAcquisitionId(), result.kind(), result.amount(),
                result.status(), result.acquisitionDate(), result.precededSubmission(), originalExtTxId,
                result.payoutGroupId());
    }

    private static ResultView acquired(long recordId) {
        return result(recordId, "PURCHASE", AMOUNT, "ACQUIRED", DAY, false);
    }

    private static AcquisitionFacts facts(RequestView request, Long fullCancelEntryId, LocalDate today,
            ResultView... results) {
        return new AcquisitionFacts(ENTRY_ID, 3L, "A", "AUTHORIZE", DAY, ORIGINAL, request, fullCancelEntryId,
                Arrays.asList(results), today, 1);
    }

    private static Map<IssueType, Verdict> judge(RequestView request, ResultView... results) {
        return AcquisitionRules.judge(facts(request, null, DAY, results));
    }

    /** Raise된 유형과 상태. */
    private static Map<IssueType, IssueStatus> raised(Map<IssueType, Verdict> verdicts) {
        return verdicts.entrySet().stream()
                .filter(entry -> entry.getValue() instanceof Verdict.Raise)
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                        entry -> ((Verdict.Raise) entry.getValue()).status()));
    }

    @Test
    void nettedWithoutResultHasNoIssue() {
        assertThat(raised(judge(request(AcquisitionRequestStatus.NETTED)))).isEmpty();
    }

    @Test
    void purchaseRejectedAsAlreadyCanceledAfterFullCancelHasNoIssue() {
        assertThat(raised(AcquisitionRules.judge(facts(rejected("ALREADY_CANCELED"), FULL_CANCEL_ENTRY_ID, DAY))))
                .isEmpty();
    }

    /** 취소 원장이 없거나 부분 취소뿐이면 전액 취소 원장 ID가 없다. */
    @Test
    void rejectedAsAlreadyCanceledWithoutFullCancelIsRejectedIssue() {
        Map<IssueType, Verdict> verdicts = judge(rejected("ALREADY_CANCELED"));

        assertThat(raised(verdicts)).containsExactly(Map.entry(IssueType.ACQUISITION_REJECTED, IssueStatus.OPEN));
        assertThat(verdicts.get(IssueType.ACQUISITION_REJECTED))
                .isEqualTo(new Verdict.Raise(IssueStatus.OPEN, null, null, "ALREADY_CANCELED", "A", 3L));
    }

    @Test
    void rejectedIssueClearsWithLastCancelEntryRef() {
        Map<IssueType, Verdict> verdicts =
                AcquisitionRules.judge(facts(rejected("ALREADY_CANCELED"), FULL_CANCEL_ENTRY_ID, DAY));

        assertThat(verdicts.get(IssueType.ACQUISITION_REJECTED))
                .isEqualTo(new Verdict.Clear("ENTRY:" + FULL_CANCEL_ENTRY_ID));
    }

    @Test
    void otherRejectCodeWithoutResultIsRejectedIssueEvenAfterFullCancel() {
        for (Long fullCancelEntryId : Arrays.asList(null, FULL_CANCEL_ENTRY_ID)) {
            Map<IssueType, Verdict> verdicts =
                    AcquisitionRules.judge(facts(rejected("TEST_REJECT"), fullCancelEntryId, DAY));

            assertThat(verdicts.get(IssueType.ACQUISITION_REJECTED))
                    .isEqualTo(new Verdict.Raise(IssueStatus.OPEN, null, null, "TEST_REJECT", "A", 3L));
        }
    }

    @Test
    void rejectedRefundIsRejectedIssueEvenAfterFullCancel() {
        RequestView refund = new RequestView(AcquisitionKind.REFUND, AcquisitionRequestStatus.REJECTED,
                "ALREADY_CANCELED", Money.won(AMOUNT), false, false);

        Map<IssueType, Verdict> verdicts = AcquisitionRules.judge(facts(refund, FULL_CANCEL_ENTRY_ID, DAY));

        assertThat(raised(verdicts)).containsExactly(Map.entry(IssueType.ACQUISITION_REJECTED, IssueStatus.OPEN));
    }

    @Test
    void rejectedResultThatPrecededSubmissionIsIgnoredExceptAsUnexpected() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "PURCHASE", AMOUNT, "REJECTED", DAY, true), acquired(2));

        assertThat(raised(verdicts))
                .containsExactly(Map.entry(IssueType.UNEXPECTED_ACQUISITION, IssueStatus.OPEN));
        assertThat(verdicts).containsKeys(IssueType.ACQUISITION_REJECTED, IssueType.DUPLICATE_ACQUISITION);
    }

    @Test
    void amountIsComparedWithFirstLoadedAcquiredResult() {
        ResultView same = acquired(1);
        ResultView different = result(2, "PURCHASE", 90_000, "ACQUIRED", DAY, false);

        assertThat(raised(judge(request(AcquisitionRequestStatus.ACCEPTED), same, different)))
                .containsOnlyKeys(IssueType.DUPLICATE_ACQUISITION);
        Map<IssueType, Verdict> reversed = judge(request(AcquisitionRequestStatus.ACCEPTED), different, same);
        assertThat(raised(reversed))
                .containsOnlyKeys(IssueType.DUPLICATE_ACQUISITION, IssueType.ACQUISITION_AMOUNT_MISMATCH);
        assertThat(reversed.get(IssueType.ACQUISITION_AMOUNT_MISMATCH)).isEqualTo(Verdict.Raise.ofMoney(
                IssueStatus.OPEN, Money.won(AMOUNT), Money.won(90_000), null, "A", 3L));
    }

    @Test
    void amountOnlyDifferenceRaisesAmountMismatchWithoutLate() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "PURCHASE", 90_000, "ACQUIRED", DAY, false));

        assertThat(raised(verdicts))
                .containsExactly(Map.entry(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.OPEN));
        assertThat(verdicts.get(IssueType.ACQUISITION_AMOUNT_MISMATCH)).isEqualTo(Verdict.Raise.ofMoney(
                IssueStatus.OPEN, Money.won(AMOUNT), Money.won(90_000), null, "A", 3L));
    }

    @Test
    void resultOnNettedOrRejectedRequestIsUnexpectedAndStopsThere() {
        for (RequestView request : List.of(request(AcquisitionRequestStatus.NETTED), rejected("TEST_REJECT"))) {
            Map<IssueType, Verdict> verdicts = judge(request,
                    result(1, "REFUND", 90_000, "REJECTED", DAY.plusDays(1), false), acquired(2));

            assertThat(raised(verdicts))
                    .containsExactly(Map.entry(IssueType.UNEXPECTED_ACQUISITION, IssueStatus.OPEN));
            assertThat(verdicts).containsOnlyKeys(IssueType.UNEXPECTED_ACQUISITION, IssueType.NOT_ACQUIRED);
        }
    }

    @Test
    void noResultIsWaitingUntilDueThenOpen() {
        for (RequestView request : Arrays.asList(null, request(AcquisitionRequestStatus.CREATED),
                request(AcquisitionRequestStatus.ACCEPTED), request(AcquisitionRequestStatus.UNKNOWN))) {
            assertThat(raised(AcquisitionRules.judge(facts(request, null, DAY.plusDays(1)))))
                    .containsExactly(Map.entry(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));
            assertThat(raised(AcquisitionRules.judge(facts(request, null, DAY.plusDays(2)))))
                    .containsExactly(Map.entry(IssueType.NOT_ACQUIRED, IssueStatus.OPEN));
        }
    }

    @Test
    void dueDateAndLateAreMeasuredFromEntryDate() {
        // 청구를 늦게 만들어 매입 영업일이 D+1이 된 경우다. 기준은 원장 영업일 D다
        RequestView request = request(AcquisitionRequestStatus.ACCEPTED);
        ResultView nextDay = result(1, "PURCHASE", AMOUNT, "ACQUIRED", DAY.plusDays(1), false);

        assertThat(raised(AcquisitionRules.judge(facts(request, null, DAY.plusDays(2)))))
                .containsExactly(Map.entry(IssueType.NOT_ACQUIRED, IssueStatus.OPEN));
        assertThat(raised(AcquisitionRules.judge(facts(request, null, DAY.plusDays(2), nextDay))))
                .containsExactly(Map.entry(IssueType.ACQUISITION_LATE, IssueStatus.OPEN));
    }

    @Test
    void notAcquiredClearsWithRequestRefWhenRequestBecomesNettedOrRejected() {
        for (RequestView request : List.of(request(AcquisitionRequestStatus.NETTED), rejected("TEST_REJECT"))) {
            assertThat(judge(request).get(IssueType.NOT_ACQUIRED))
                    .isEqualTo(new Verdict.Clear("ACQREQ:ACQ-" + ENTRY_ID));
        }
    }

    @Test
    void sentUnknownRequestWithResultIsComparedLikeAccepted() {
        Map<IssueType, Verdict> unknown = judge(request(AcquisitionRequestStatus.UNKNOWN), acquired(1));

        assertThat(unknown).isEqualTo(judge(request(AcquisitionRequestStatus.ACCEPTED), acquired(1)));
        assertThat(raised(unknown)).isEmpty();
        assertThat(unknown).containsKeys(IssueType.ACQUISITION_AMOUNT_MISMATCH);
        assertThat(unknown.get(IssueType.NOT_ACQUIRED)).isEqualTo(new Verdict.Clear("ACQREC_ID:1"));
    }

    @Test
    void resultThatPrecededSubmissionIsUnexpectedAndNotUsable() {
        ResultView preceded = result(1, "PURCHASE", AMOUNT, "ACQUIRED", DAY, true);
        for (RequestView request : List.of(request(AcquisitionRequestStatus.CREATED),
                request(AcquisitionRequestStatus.ACCEPTED))) {
            Map<IssueType, Verdict> verdicts = judge(request, preceded);

            assertThat(raised(verdicts)).containsOnly(
                    Map.entry(IssueType.UNEXPECTED_ACQUISITION, IssueStatus.OPEN),
                    Map.entry(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));
            assertThat(verdicts).doesNotContainKey(IssueType.ACQUISITION_AMOUNT_MISMATCH);
        }
    }

    @Test
    void rejectedResultRaisesRejectedEvenWithAcquiredOne() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "PURCHASE", AMOUNT, "REJECTED", DAY, false), acquired(2));

        assertThat(raised(verdicts)).containsOnly(
                Map.entry(IssueType.ACQUISITION_REJECTED, IssueStatus.OPEN),
                Map.entry(IssueType.DUPLICATE_ACQUISITION, IssueStatus.OPEN));
        assertThat(((Verdict.Raise) verdicts.get(IssueType.ACQUISITION_REJECTED)).detail())
                .isEqualTo("RESULT_REJECTED");
    }

    @Test
    void kindMismatchSkipsAmountAndLate() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "REFUND", 90_000, "ACQUIRED", DAY.plusDays(1), false));

        assertThat(raised(verdicts))
                .containsExactly(Map.entry(IssueType.ACQUISITION_KIND_MISMATCH, IssueStatus.OPEN));
        assertThat(verdicts).doesNotContainKeys(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueType.ACQUISITION_LATE);
    }

    @Test
    void amountMismatchAndLateAreIndependent() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false));

        assertThat(raised(verdicts)).containsOnly(
                Map.entry(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.OPEN),
                Map.entry(IssueType.ACQUISITION_LATE, IssueStatus.OPEN));
    }

    @Test
    void twoResultsAreDuplicateRegardlessOfStatus() {
        for (String status : List.of("ACQUIRED", "REJECTED")) {
            Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                    result(1, "PURCHASE", AMOUNT, status, DAY, false),
                    result(2, "PURCHASE", AMOUNT, status, DAY, false));

            assertThat(raised(verdicts)).containsEntry(IssueType.DUPLICATE_ACQUISITION, IssueStatus.OPEN);
        }
    }

    @Test
    void differentOriginalRaisesOriginalMismatchAndSkipsAmountAndLate() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                withOriginal(result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false), OTHER_ORIGINAL));

        assertThat(raised(verdicts))
                .containsExactly(Map.entry(IssueType.ACQUISITION_ORIGINAL_MISMATCH, IssueStatus.OPEN));
        assertThat(verdicts.get(IssueType.ACQUISITION_ORIGINAL_MISMATCH))
                .isEqualTo(new Verdict.Raise(IssueStatus.OPEN, null, null, null, "A", 3L));
        assertThat(verdicts.get(IssueType.ACQUISITION_KIND_MISMATCH)).isEqualTo(new Verdict.Clear(null));
        assertThat(verdicts).doesNotContainKeys(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueType.ACQUISITION_LATE);
    }

    @Test
    void kindMismatchDoesNotEvaluateOriginal() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                withOriginal(result(1, "REFUND", AMOUNT, "ACQUIRED", DAY, false), OTHER_ORIGINAL));

        assertThat(raised(verdicts))
                .containsExactly(Map.entry(IssueType.ACQUISITION_KIND_MISMATCH, IssueStatus.OPEN));
        assertThat(verdicts).doesNotContainKey(IssueType.ACQUISITION_ORIGINAL_MISMATCH);
    }

    @Test
    void sameOriginalClearsOriginalMismatch() {
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED), acquired(1));

        assertThat(verdicts.get(IssueType.ACQUISITION_ORIGINAL_MISMATCH)).isEqualTo(new Verdict.Clear(null));
        assertThat(verdicts).containsKeys(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueType.ACQUISITION_LATE);
    }

    @Test
    void resultWithoutOriginalIsNotCompared() {
        // V10 이전에 적재한 행
        Map<IssueType, Verdict> verdicts = judge(request(AcquisitionRequestStatus.ACCEPTED),
                withOriginal(result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false), null));

        assertThat(verdicts).doesNotContainKey(IssueType.ACQUISITION_ORIGINAL_MISMATCH);
        assertThat(raised(verdicts)).containsOnly(
                Map.entry(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.OPEN),
                Map.entry(IssueType.ACQUISITION_LATE, IssueStatus.OPEN));
    }

    @Test
    void existingVerdictsAreUnchangedForMatchingOriginal() {
        RequestView request = request(AcquisitionRequestStatus.ACCEPTED);

        assertThat(raised(judge(request, acquired(1)))).isEmpty();
        assertThat(raised(judge(request, result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false))))
                .containsOnly(Map.entry(IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.OPEN),
                        Map.entry(IssueType.ACQUISITION_LATE, IssueStatus.OPEN));
        assertThat(raised(judge(request, acquired(1), acquired(2))))
                .containsExactly(Map.entry(IssueType.DUPLICATE_ACQUISITION, IssueStatus.OPEN));
        assertThat(raised(judge(request, result(1, "PURCHASE", AMOUNT, "REJECTED", DAY, false))))
                .containsExactly(Map.entry(IssueType.ACQUISITION_REJECTED, IssueStatus.OPEN));
    }

    @Test
    void recognizedIsFirstUsableAcquiredWithSameKindAndOriginal() {
        ResultView preceded = result(1, "PURCHASE", AMOUNT, "ACQUIRED", DAY, true);
        ResultView refused = result(2, "PURCHASE", AMOUNT, "REJECTED", DAY, false);

        for (AcquisitionRequestStatus status : List.of(AcquisitionRequestStatus.ACCEPTED,
                AcquisitionRequestStatus.UNKNOWN)) {
            assertThat(recognized(request(status), preceded, refused, acquired(3), acquired(4)))
                    .contains(acquired(3));
        }
    }

    @Test
    void amountMismatchIsStillRecognized() {
        ResultView different = result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false);

        assertThat(recognized(request(AcquisitionRequestStatus.ACCEPTED), different)).contains(different);
    }

    @Test
    void firstResultFailingKindOrOriginalMeansNoneRecognized() {
        // 둘째 결과가 조건을 만족해도 넘어가지 않는다
        for (ResultView first : List.of(result(1, "REFUND", AMOUNT, "ACQUIRED", DAY, false),
                withOriginal(acquired(1), OTHER_ORIGINAL), withOriginal(acquired(1), null))) {
            assertThat(recognized(request(AcquisitionRequestStatus.ACCEPTED), first, acquired(2))).isEmpty();
        }
    }

    @Test
    void unsentSettledOrPrecededHaveNoRecognizedResult() {
        for (RequestView request : List.of(request(AcquisitionRequestStatus.CREATED),
                request(AcquisitionRequestStatus.NETTED), rejected("TEST_REJECT"))) {
            assertThat(recognized(request, acquired(1))).isEmpty();
        }
        assertThat(recognized(request(AcquisitionRequestStatus.ACCEPTED),
                result(1, "PURCHASE", AMOUNT, "ACQUIRED", DAY, true))).isEmpty();
        assertThat(recognized(null)).isEmpty();
    }

    @Test
    void exclusionReasonsInOrder() {
        RequestView accepted = request(AcquisitionRequestStatus.ACCEPTED);
        ResultView preceded = result(1, "REFUND", AMOUNT, "ACQUIRED", DAY, true);
        ResultView otherBoth = withOriginal(result(2, "REFUND", AMOUNT, "ACQUIRED", DAY, false), OTHER_ORIGINAL);

        // 앞의 사유와 뒤의 사유가 겹치면 앞의 것이다
        assertThat(exclusion(request(AcquisitionRequestStatus.CREATED), 1, preceded))
                .contains(Exclusion.REQUEST_NOT_SENT);
        for (RequestView settled : List.of(request(AcquisitionRequestStatus.NETTED), rejected("TEST_REJECT"))) {
            assertThat(exclusion(settled, 1, preceded)).contains(Exclusion.REQUEST_SETTLED);
        }
        assertThat(exclusion(accepted, 1, preceded, acquired(2))).contains(Exclusion.PRECEDED_SUBMISSION);
        assertThat(exclusion(accepted, 2, acquired(1), otherBoth)).contains(Exclusion.NOT_FIRST);
        assertThat(exclusion(accepted, 2, otherBoth)).contains(Exclusion.KIND_MISMATCH);
        for (String original : Arrays.asList(OTHER_ORIGINAL, null)) {
            assertThat(exclusion(accepted, 1, withOriginal(acquired(1), original)))
                    .contains(Exclusion.ORIGINAL_MISMATCH);
        }
        assertThat(exclusion(accepted, 1, acquired(1))).isEmpty();
    }

    @Test
    void exclusionIsEmptyExactlyForRecognizedResult() {
        ResultView preceded = result(1, "PURCHASE", AMOUNT, "ACQUIRED", DAY, true);
        ResultView otherBoth = withOriginal(result(2, "REFUND", AMOUNT, "ACQUIRED", DAY, false), OTHER_ORIGINAL);
        List<List<ResultView>> resultSets = List.of(
                List.of(preceded, result(2, "PURCHASE", AMOUNT, "REJECTED", DAY, false), acquired(3), acquired(4)),
                List.of(result(1, "PURCHASE", 90_000, "ACQUIRED", DAY.plusDays(1), false)),
                List.of(result(1, "REFUND", AMOUNT, "ACQUIRED", DAY, false), acquired(2)),
                List.of(withOriginal(acquired(1), OTHER_ORIGINAL), acquired(2)),
                List.of(withOriginal(acquired(1), null), acquired(2)),
                List.of(acquired(1)),
                List.of(preceded),
                List.of(preceded, acquired(2)),
                List.of(acquired(1), otherBoth),
                List.of(otherBoth));
        List<RequestView> requests = List.of(request(AcquisitionRequestStatus.CREATED),
                request(AcquisitionRequestStatus.ACCEPTED), request(AcquisitionRequestStatus.UNKNOWN),
                request(AcquisitionRequestStatus.NETTED), rejected("TEST_REJECT"));

        for (RequestView request : requests) {
            for (List<ResultView> results : resultSets) {
                AcquisitionFacts facts = facts(request, null, DAY, results.toArray(ResultView[]::new));
                Optional<ResultView> recognized = AcquisitionRules.recognized(facts);
                for (ResultView candidate : results) {
                    if (!candidate.status().equals("ACQUIRED")) {
                        continue;
                    }
                    assertThat(AcquisitionRules.exclusionOf(facts, candidate.recordId()).isEmpty())
                            .as("%s %s recordId=%d", request.status(), results, candidate.recordId())
                            .isEqualTo(recognized.filter(candidate::equals).isPresent());
                }
            }
        }
    }

    private static Optional<ResultView> recognized(RequestView request, ResultView... results) {
        return AcquisitionRules.recognized(facts(request, null, DAY, results));
    }

    private static Optional<Exclusion> exclusion(RequestView request, long recordId, ResultView... results) {
        return AcquisitionRules.exclusionOf(facts(request, null, DAY, results), recordId);
    }
}
