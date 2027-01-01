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
import java.util.Optional;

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

    /** 매입 결과가 인정 결과가 아닌 사유. 선언 순서가 판정 순서다. */
    public enum Exclusion {
        /** 대응 청구가 없는 결과. 원장 단위의 판정 밖이라 호출자가 직접 붙인다. */
        NO_REQUEST,
        REQUEST_NOT_SENT,
        REQUEST_SETTLED,
        PRECEDED_SUBMISSION,
        NOT_FIRST,
        KIND_MISMATCH,
        ORIGINAL_MISMATCH
    }

    private AcquisitionRules() {
    }

    /**
     * 인정 결과(설계 5.6). 전송된 청구의 비교 대상 결과가 종류와 원승인까지 청구와 같을 때만 있다. 금액은 보지
     * 않고, 조건에 어긋나도 둘째 결과로 넘어가지 않는다.
     */
    public static Optional<ResultView> recognized(AcquisitionFacts facts) {
        return comparable(facts).filter(result -> sameKind(facts, result) && sameOriginal(facts, result));
    }

    /**
     * 결과가 인정 결과가 아닌 사유. 인정 결과면 비어 있다.
     *
     * @param recordId facts.results() 안의 ACQUIRED 결과
     */
    public static Optional<Exclusion> exclusionOf(AcquisitionFacts facts, long recordId) {
        ResultView target = facts.results().stream()
                .filter(result -> result.recordId() == recordId && ACQUIRED.equals(result.status())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "원장의 ACQUIRED 결과가 아닙니다: entryId=" + facts.entryId() + ", recordId=" + recordId));
        RequestView request = facts.request();
        if (request.unsent()) {
            return Optional.of(Exclusion.REQUEST_NOT_SENT);
        }
        if (settled(request)) {
            return Optional.of(Exclusion.REQUEST_SETTLED);
        }
        if (target.precededSubmission()) {
            return Optional.of(Exclusion.PRECEDED_SUBMISSION);
        }
        if (comparable(facts).filter(first -> first.recordId() == recordId).isEmpty()) {
            return Optional.of(Exclusion.NOT_FIRST);
        }
        if (!sameKind(facts, target)) {
            return Optional.of(Exclusion.KIND_MISMATCH);
        }
        return sameOriginal(facts, target) ? Optional.empty() : Optional.of(Exclusion.ORIGINAL_MISMATCH);
    }

    public static Map<IssueType, Verdict> judge(AcquisitionFacts facts) {
        RequestView request = facts.request();
        List<ResultView> usable = facts.results().stream().filter(result -> !result.precededSubmission()).toList();
        boolean settled = request != null && settled(request);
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
        comparable(facts).ifPresent(result -> compare(facts, result, verdicts));
        return verdicts;
    }

    /**
     * 청구와 내용을 비교하는 결과. 전송된 청구의, 전송보다 먼저 오지 않은 ACQUIRED 가운데 먼저 적재된 한 건이다.
     * 판정과 인정 결과가 함께 쓴다.
     */
    private static Optional<ResultView> comparable(AcquisitionFacts facts) {
        if (facts.request() == null || !facts.request().sent()) {
            return Optional.empty();
        }
        return facts.results().stream()
                .filter(result -> !result.precededSubmission() && ACQUIRED.equals(result.status())).findFirst();
    }

    private static boolean settled(RequestView request) {
        return request.status() == AcquisitionRequestStatus.NETTED
                || request.status() == AcquisitionRequestStatus.REJECTED;
    }

    private static boolean sameKind(AcquisitionFacts facts, ResultView result) {
        return facts.request().kind().name().equals(result.kind());
    }

    /** 원승인이 비어 있는 결과는 같지 않다. */
    private static boolean sameOriginal(AcquisitionFacts facts, ResultView result) {
        return facts.originalExtTxId().equals(result.originalExtTxId());
    }

    private static Verdict notAcquired(AcquisitionFacts facts, List<ResultView> usable, boolean settled) {
        if (!usable.isEmpty()) {
            return new Verdict.Clear(SourceRef.of("ACQREC_ID", usable.getFirst().recordId()));
        }
        if (settled) {
            return new Verdict.Clear(SourceRef.of("ACQREQ", "ACQ-" + facts.entryId()));
        }
        // 청구 영업일은 전송 작업을 거른 날만큼 밀리므로 기한은 원장 영업일부터 잰다
        boolean overdue = facts.today().isAfter(facts.entryDate().plusDays(facts.acquisitionDueDays()));
        return raise(facts, overdue ? IssueStatus.OPEN : IssueStatus.WAITING, null, null, null);
    }

    private static Verdict rejected(AcquisitionFacts facts, List<ResultView> usable, boolean sent) {
        RequestView request = facts.request();
        if (request != null && request.status() == AcquisitionRequestStatus.REJECTED && facts.results().isEmpty()) {
            // 매입 전 전액 취소로 거절된 승인 청구는 불일치가 아니다. 부분 취소뿐이면 남은 금액이 청구되지 않은 것이다
            boolean canceledBeforeAcquisition = request.kind() == AcquisitionKind.PURCHASE
                    && ALREADY_CANCELED.equals(request.rejectCode()) && facts.fullCancelEntryId() != null;
            return canceledBeforeAcquisition
                    ? new Verdict.Clear(SourceRef.of("ENTRY", facts.fullCancelEntryId()))
                    : raise(facts, IssueStatus.OPEN, null, null, request.rejectCode());
        }
        return sent && usable.stream().anyMatch(result -> REJECTED.equals(result.status()))
                ? raise(facts, IssueStatus.OPEN, null, null, RESULT_REJECTED)
                : new Verdict.Clear(null);
    }

    /**
     * 종류가 다르면 원승인·금액·지연을, 원승인이 다르면 금액·지연을 비교하지 않는다. 원승인이 비어 있는 결과는 원승인을
     * 평가하지 않는다.
     */
    private static void compare(AcquisitionFacts facts, ResultView result, Map<IssueType, Verdict> verdicts) {
        RequestView request = facts.request();
        boolean sameKind = sameKind(facts, result);
        verdicts.put(IssueType.ACQUISITION_KIND_MISMATCH, openIf(facts, !sameKind));
        if (!sameKind) {
            return;
        }
        if (result.originalExtTxId() != null) {
            boolean sameOriginal = sameOriginal(facts, result);
            verdicts.put(IssueType.ACQUISITION_ORIGINAL_MISMATCH, openIf(facts, !sameOriginal));
            if (!sameOriginal) {
                return;
            }
        }
        verdicts.put(IssueType.ACQUISITION_AMOUNT_MISMATCH, request.amount().equals(result.amount())
                ? new Verdict.Clear(null)
                : raise(facts, IssueStatus.OPEN, request.amount(), result.amount(), null));
        verdicts.put(IssueType.ACQUISITION_LATE,
                openIf(facts, result.acquisitionDate().isAfter(facts.entryDate())));
    }

    private static Verdict openIf(AcquisitionFacts facts, boolean condition) {
        return condition ? raise(facts, IssueStatus.OPEN, null, null, null) : new Verdict.Clear(null);
    }

    private static Verdict.Raise raise(AcquisitionFacts facts, IssueStatus status, Money expected, Money actual,
            String detail) {
        return Verdict.Raise.ofMoney(status, expected, actual, detail, facts.provider(), facts.paymentId());
    }
}
