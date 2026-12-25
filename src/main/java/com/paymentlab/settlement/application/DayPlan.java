package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.StepState;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;

/**
 * 영업일 D의 지금 판정(4d 설계 5.3). 한 읽기 트랜잭션에서 읽은 값이다.
 *
 * @param providers          결제사 이름 순의 단계 판정
 * @param unmet              마감의 선행 조건 가운데 채우지 못한 것
 * @param prepared           끝나지 않은 마감 회차(어느 영업일의 것이든). 없으면 null
 * @param candidates         후보 그룹 수. 미완료 회차가 있으면 평가하지 않아 0이다
 * @param included           후보 가운데 포함될 그룹 수
 * @param pendingAdjustments 대기 중인 조정 수
 */
public record DayPlan(LocalDate businessDate, Instant submitDeadline, boolean submitDeadlinePassed,
        SortedMap<String, List<ChainRules.StepView>> providers, Set<Unmet> unmet, PreparedRun prepared,
        int candidates, int included, int pendingAdjustments) {

    public record PreparedRun(long settlementRunId, LocalDate businessDate) {
    }

    /** 결제사마다 ①이 끝났거나 넘어감이고 ②③④가 끝났다. */
    public boolean stepsFinished() {
        return providers.values().stream()
                .flatMap(List::stream)
                .allMatch(step -> step.state() == StepState.DONE
                        || step.step() == ChainStep.SUBMIT && step.state() == StepState.WAIVED);
    }

    public boolean reconcileNeeded() {
        return !unmet.isEmpty();
    }

    public boolean closeNeeded() {
        return prepared == null && unmet.isEmpty() && (included > 0 || pendingAdjustments > 0);
    }

    /**
     * 미완료 회차가 있으면 "후보가 없다"가 확정됐다는 뜻이 아니므로 거짓이다. 대기 중인 조정이 있으면 마감이 남은
     * 것이라 거짓이다.
     */
    public boolean done() {
        return prepared == null && stepsFinished() && unmet.isEmpty() && candidates == 0 && pendingAdjustments == 0;
    }
}
