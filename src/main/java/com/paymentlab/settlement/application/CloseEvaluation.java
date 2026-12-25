package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 영업일 D를 지금 마감하면 어떻게 되는지의 평가. 준비 단계와 후보 조회가 같은 값을 쓴다.
 *
 * @param policyVersion D에 적용할 정책 버전. 없으면 null
 * @param candidates 후보 그룹과 판정. 그룹 키의 바이트 순
 * @param pendingAdjustments 어느 항목에도 없는 조정. adjustment_ref의 바이트 순
 */
public record CloseEvaluation(LocalDate businessDate, Set<Unmet> unmet, String policyVersion,
        List<Candidate> candidates, List<SettlementAdjustment> pendingAdjustments) {

    public record Candidate(PayoutGroupKey key, CloseRules.Decision decision) {
    }

    /** 확정할 그룹도 조정도 없으면 true. */
    public boolean nothingToClose() {
        return pendingAdjustments.isEmpty() && candidates.stream()
                .noneMatch(candidate -> candidate.decision().disposition() == TargetDisposition.INCLUDED);
    }
}
