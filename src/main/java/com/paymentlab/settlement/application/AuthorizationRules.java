package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.AuthorizationFacts.ExternalTx;
import com.paymentlab.settlement.application.AuthorizationFacts.InternalAttempt;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.shared.money.Money;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * 승인 대사 판정표(설계 5.7). 평가하지 않은 유형은 결과에 넣지 않는다. 존재 여부를 보는 유형과
 * DUPLICATE_EXTERNAL은 항상 평가하고, 금액·ID 비교는 외부 기록 하나와 원장이 짝지어질 때만 한다.
 */
public final class AuthorizationRules {

    private static final String NO_ATTEMPT = "NO_ATTEMPT";

    private AuthorizationRules() {
    }

    public static Map<IssueType, Verdict> judge(AuthorizationFacts facts) {
        Map<IssueType, Verdict> verdicts = new EnumMap<>(IssueType.class);
        verdicts.put(IssueType.DUPLICATE_EXTERNAL, duplicate(facts));
        verdicts.put(IssueType.EXTERNAL_MISSING, externalMissing(facts));
        verdicts.put(IssueType.INTERNAL_MISSING, internalMissing(facts));
        InternalAttempt attempt = facts.attempt();
        if (facts.external().size() == 1 && hasEntry(facts)) {
            ExternalTx external = facts.external().getFirst();
            verdicts.put(IssueType.AMOUNT_MISMATCH, amountMismatch(facts, external));
            boolean idMatches = Objects.equals(external.extTxId(), attempt.extTxId())
                    && (!"CANCEL".equals(facts.key().kind())
                            || Objects.equals(external.originalExtTxId(), attempt.authorizationExtTxId()));
            verdicts.put(IssueType.EXTERNAL_ID_MISMATCH,
                    idMatches ? new Verdict.Clear(null) : raise(facts, IssueStatus.OPEN, null, null, null));
        }
        return verdicts;
    }

    private static Verdict duplicate(AuthorizationFacts facts) {
        return facts.external().stream().map(ExternalTx::extTxId).distinct().count() > 1
                ? raise(facts, IssueStatus.OPEN, null, null, null)
                : new Verdict.Clear(null);
    }

    private static Verdict externalMissing(AuthorizationFacts facts) {
        if (!facts.external().isEmpty()) {
            long firstLoaded = facts.external().stream()
                    .min(Comparator.comparingLong(ExternalTx::recordId)).orElseThrow().recordId();
            return new Verdict.Clear(SourceRef.of("TXREC", firstLoaded));
        }
        if (!hasEntry(facts)) {
            return new Verdict.Clear(null);
        }
        boolean waiting = !facts.missingFileDates().isEmpty() && !overdue(facts, facts.attempt().entryDate());
        return raise(facts, waiting ? IssueStatus.WAITING : IssueStatus.OPEN, null, null, null);
    }

    private static Verdict internalMissing(AuthorizationFacts facts) {
        if (hasEntry(facts)) {
            return new Verdict.Clear(SourceRef.of("ENTRY", facts.attempt().entryId()));
        }
        if (facts.external().isEmpty()) {
            return new Verdict.Clear(null);
        }
        String status = facts.attempt() == null ? NO_ATTEMPT : facts.attempt().status();
        LocalDate earliest = facts.external().stream().map(ExternalTx::businessDate)
                .min(Comparator.naturalOrder()).orElseThrow();
        boolean pending = "SENDING".equals(status) || "UNKNOWN".equals(status);
        return raise(facts, pending && !overdue(facts, earliest) ? IssueStatus.WAITING : IssueStatus.OPEN,
                null, null, status);
    }

    private static Verdict amountMismatch(AuthorizationFacts facts, ExternalTx external) {
        Money internal = facts.attempt().amount();
        return internal.equals(external.amount())
                ? new Verdict.Clear(null)
                : raise(facts, IssueStatus.OPEN, internal, external.amount(), null);
    }

    private static boolean hasEntry(AuthorizationFacts facts) {
        return facts.attempt() != null && facts.attempt().hasEntry();
    }

    private static boolean overdue(AuthorizationFacts facts, LocalDate baseDate) {
        return facts.today().isAfter(baseDate.plusDays(facts.pendingDueDays()));
    }

    private static Verdict.Raise raise(AuthorizationFacts facts, IssueStatus status, Money expected, Money actual,
            String detail) {
        Long paymentId = facts.attempt() == null ? null : facts.attempt().paymentId();
        return Verdict.Raise.ofMoney(status, expected, actual, detail, facts.key().provider(), paymentId);
    }
}
