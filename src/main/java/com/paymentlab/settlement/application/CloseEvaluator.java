package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.CloseEvaluation.Candidate;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.infrastructure.CloseCandidateReader;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.GroupIssueReader;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 영업일의 선행 조건과 후보별 포함·제외를 평가한다(4c 설계 5.3). 아무것도 쓰지 않는다. */
@Component
public class CloseEvaluator {

    private final ClosePreconditionReader preconditions;
    private final CloseCandidateReader candidateReader;
    private final FeePolicyReader feePolicies;
    private final PayoutGroupFactsReader payoutGroupFacts;
    private final GroupIssueReader groupIssues;
    private final SettlementAdjustmentRepository adjustments;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public CloseEvaluator(ClosePreconditionReader preconditions, CloseCandidateReader candidateReader,
            FeePolicyReader feePolicies, PayoutGroupFactsReader payoutGroupFacts, GroupIssueReader groupIssues,
            SettlementAdjustmentRepository adjustments, BusinessCalendar calendar, Clock clock) {
        this.preconditions = preconditions;
        this.candidateReader = candidateReader;
        this.feePolicies = feePolicies;
        this.payoutGroupFacts = payoutGroupFacts;
        this.groupIssues = groupIssues;
        this.adjustments = adjustments;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public CloseEvaluation evaluate(LocalDate businessDate) {
        FeePolicy policy = feePolicies.applicableOn(businessDate);
        LocalDate today = calendar.today(clock);
        List<Candidate> candidates = candidateReader.candidates(businessDate).stream()
                .map(key -> evaluate(key, today, policy))
                .toList();
        return new CloseEvaluation(businessDate, preconditions.unmet(businessDate), policy.version(), candidates,
                adjustments.findPending());
    }

    private Candidate evaluate(PayoutGroupKey key, LocalDate today, FeePolicy policy) {
        // 후보는 지급 예정이나 매입 결과에서 골랐으므로 근거가 있다
        PayoutGroupDetail detail = payoutGroupFacts.detail(key, today, policy).orElseThrow();
        return new Candidate(key,
                CloseRules.decide(detail.facts(), detail.members(), groupIssues.attachedTo(key, detail)));
    }
}
