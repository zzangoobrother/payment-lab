package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.AcquisitionFacts.RequestView;
import com.paymentlab.settlement.application.AcquisitionFacts.ResultView;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 매입 대사 판정표(설계 5.7). 평가하지 않은 유형은 결과에 넣지 않는다. NOT_ACQUIRED와
 * UNEXPECTED_ACQUISITION은 항상 평가하고, 결과와의 비교는 전송 뒤에 적재된 결과로만 한다.
 */
public final class AcquisitionRules {

    private static final String ACQUIRED = "ACQUIRED";
    private static final String REJECTED = "REJECTED";
    private static final String ALREADY_CANCELED = "ALREADY_CANCELED";
    /** 청구는 접수됐지만 매입 결과가 거절일 때의 detail. */
    private static final String RESULT_REJECTED = "RESULT_REJECTED";

    private AcquisitionRules() {
    }

    public static Map<IssueType, Verdict> judge(AcquisitionFacts facts) {
        RequestView request = facts.request();
        List<ResultView> usable = facts.results().stream().filter(result -> !result.precededSubmission()).toList();
        boolean settled = request != null && (request.status() == AcquisitionRequestStatus.NETTED
                || request.status() == AcquisitionRequestStatus.REJECTED);
        boolean resultOnSettled = settled && !facts.results().isEmpty();

        Map<IssueType, Verdict> verdicts = new EnumMap<>(IssueType.class);
        verdicts.put(IssueType.UNEXPECTED_ACQUISITION,
                openIf(facts, resultOnSettled || usable.size() < facts.results().size()));
        verdicts.put(IssueType.NOT_ACQUIRED, notAcquired(facts, usable, settled));
        if (resultOnSettled) {
            return verdicts;
        }
        boolean sent = request != null && request.sent();
        verdicts.put(IssueType.ACQUISITION_REJECTED, rejected(facts, usable, sent));
        verdicts.put(IssueType.DUPLICATE_ACQUISITION, openIf(facts, sent && usable.size() > 1));
        if (sent) {
            usable.stream().filter(result -> ACQUIRED.equals(result.status())).findFirst()
                    .ifPresent(result -> compare(facts, result, verdicts));
        }
        return verdicts;
    }

    private static Verdict notAcquired(AcquisitionFacts facts, List<ResultView> usable, boolean settled) {
        if (!usable.isEmpty()) {
            return new Verdict.Clear(SourceRef.of("ACQREC_ID", usable.getFirst().recordId()));
        }
        if (settled) {
            return new Verdict.Clear(SourceRef.of("ACQREQ", "ACQ-" + facts.entryId()));
        }
        LocalDate baseDate = facts.request() == null ? facts.entryDate() : facts.request().businessDate();
        boolean overdue = facts.today().isAfter(baseDate.plusDays(facts.acquisitionDueDays()));
        return raise(facts, overdue ? IssueStatus.OPEN : IssueStatus.WAITING, null, null, null);
    }

    private static Verdict rejected(AcquisitionFacts facts, List<ResultView> usable, boolean sent) {
        RequestView request = facts.request();
        if (request != null && request.status() == AcquisitionRequestStatus.REJECTED && facts.results().isEmpty()) {
            // 매입 전 취소로 거절된 승인 청구는 불일치가 아니다
            boolean canceledBeforeAcquisition = request.kind() == AcquisitionKind.PURCHASE
                    && ALREADY_CANCELED.equals(request.rejectCode()) && facts.cancelEntryIdOnLeg() != null;
            return canceledBeforeAcquisition
                    ? new Verdict.Clear(SourceRef.of("ENTRY", facts.cancelEntryIdOnLeg()))
                    : raise(facts, IssueStatus.OPEN, null, null, request.rejectCode());
        }
        return sent && usable.stream().anyMatch(result -> REJECTED.equals(result.status()))
                ? raise(facts, IssueStatus.OPEN, null, null, RESULT_REJECTED)
                : new Verdict.Clear(null);
    }

    /** 종류가 다르면 금액과 지연은 비교하지 않는다. */
    private static void compare(AcquisitionFacts facts, ResultView result, Map<IssueType, Verdict> verdicts) {
        RequestView request = facts.request();
        boolean sameKind = request.kind().name().equals(result.kind());
        verdicts.put(IssueType.ACQUISITION_KIND_MISMATCH, openIf(facts, !sameKind));
        if (!sameKind) {
            return;
        }
        verdicts.put(IssueType.ACQUISITION_AMOUNT_MISMATCH, request.amount().equals(result.amount())
                ? new Verdict.Clear(null)
                : raise(facts, IssueStatus.OPEN, request.amount(), result.amount(), null));
        verdicts.put(IssueType.ACQUISITION_LATE,
                openIf(facts, result.acquisitionDate().isAfter(request.businessDate())));
    }

    private static Verdict openIf(AcquisitionFacts facts, boolean condition) {
        return condition ? raise(facts, IssueStatus.OPEN, null, null, null) : new Verdict.Clear(null);
    }

    private static Verdict.Raise raise(AcquisitionFacts facts, IssueStatus status, Money expected, Money actual,
            String detail) {
        return new Verdict.Raise(status, expected, actual, detail, facts.provider(), facts.paymentId());
    }
}
