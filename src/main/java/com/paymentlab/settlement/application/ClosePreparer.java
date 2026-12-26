package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.CloseEvaluation.Candidate;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마감의 준비 트랜잭션(4c 설계 5.3). 선행 조건을 확인하고 대상과 정책을 고정한 회차를 만든다. 작업 시작 잠금을
 * 잡으므로 확인과 고정 사이에 정책 등록·수동 종결·조정 기록이 끼어들지 않는다.
 */
@Component
public class ClosePreparer {

    private final JobStartLock jobStartLock;
    private final RunGuard guard;
    private final ClosePreconditionReader preconditions;
    private final CloseEvaluator evaluator;
    private final SettlementRunRepository runs;
    private final SettlementRunTargetRepository targets;
    private final SettlementHooks hooks;

    public ClosePreparer(JobStartLock jobStartLock, RunGuard guard, ClosePreconditionReader preconditions,
            CloseEvaluator evaluator, SettlementRunRepository runs, SettlementRunTargetRepository targets,
            SettlementHooks hooks) {
        this.jobStartLock = jobStartLock;
        this.guard = guard;
        this.preconditions = preconditions;
        this.evaluator = evaluator;
        this.runs = runs;
        this.targets = targets;
        this.hooks = hooks;
    }

    /** @param settlementRunId 만든 회차. 확정할 것이 없어 만들지 않았으면 null */
    public record Prepared(Long settlementRunId, CloseEvaluation evaluation) {
    }

    /**
     * @throws SettlementCloseNotReadyException 선행 조건을 채우지 못했을 때
     * @throws RunLostException                 실행이 중단 처리됐을 때
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Prepared prepare(RunContext run, LocalDate businessDate) {
        Instant now = jobStartLock.acquire();
        guard.requireOwned(run);
        // 잠금을 쥔 채 버릴 평가를 하지 않도록 선행 조건부터 확인한다
        Set<Unmet> unmet = preconditions.unmet(businessDate);
        if (!unmet.isEmpty()) {
            throw new SettlementCloseNotReadyException(unmet);
        }
        CloseEvaluation evaluation = evaluator.evaluate(businessDate);
        long included = evaluation.candidates().stream()
                .filter(candidate -> candidate.decision().disposition() == TargetDisposition.INCLUDED)
                .count();
        if (evaluation.nothingToClose()) {
            count(run, evaluation, included);
            guard.renewLease(run);
            return new Prepared(null, evaluation);
        }
        SettlementRun prepared = runs.save(SettlementRun.prepare(businessDate, runs.maxRevision(businessDate) + 1,
                evaluation.policyVersion(), run.request().triggeredBy(), run.request().reason(), now));
        long runId = prepared.id();
        evaluation.candidates().forEach(candidate -> targets.save(target(runId, candidate)));
        evaluation.pendingAdjustments()
                .forEach(adjustment -> targets.save(SettlementRunTarget.adjustment(runId, adjustment)));
        run.counters().add("settlementRunId", runId);
        run.counters().add("revision", prepared.revision());
        count(run, evaluation, included);
        hooks.beforeClosePrepareCommit(businessDate);
        // 트랜잭션이 lease보다 길었어도 커밋한 뒤에 만료로 보이지 않게 마지막에 다시 잡는다
        guard.renewLease(run);
        return new Prepared(runId, evaluation);
    }

    /** 요약에 건수를 더해 같은 트랜잭션에 저장한다. */
    private void count(RunContext run, CloseEvaluation evaluation, long included) {
        run.counters().add("candidates", evaluation.candidates().size());
        run.counters().add("included", included);
        run.counters().add("excluded", evaluation.candidates().size() - included);
        run.counters().add("adjustments", evaluation.pendingAdjustments().size());
        guard.saveProgress(run);
    }

    private static SettlementRunTarget target(long runId, Candidate candidate) {
        CloseRules.Decision decision = candidate.decision();
        return SettlementRunTarget.group(runId, candidate.key().provider(), candidate.key().payoutGroupId(),
                decision.disposition(), decision.reason(), decision.openIssueIds().size(),
                decision.closedIssueCount());
    }
}
