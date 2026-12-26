package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 판정 결과를 이슈 행에 반영한다(설계 5.7 이슈의 수명). 평가하지 않은 것은 해소가 아니므로
 * 넘겨받지 않은 유형의 이슈는 건드리지 않는다.
 */
@Component
public class IssueRecorder {

    private final ReconciliationIssueRepository repository;
    private final RunGuard guard;
    private final SettlementHooks hooks;
    private final Clock clock;

    public IssueRecorder(ReconciliationIssueRepository repository, RunGuard guard, SettlementHooks hooks,
            Clock clock) {
        this.repository = repository;
        this.guard = guard;
        this.hooks = hooks;
        this.clock = clock;
    }

    /** 이슈를 쓰는 단위 하나(원천)와 그 판정. */
    public record IssueUnit(String sourceRef, Map<IssueType, Verdict> verdicts) {
    }

    private record IssueKey(String sourceRef, IssueType type) {
    }

    /**
     * 단위 하나의 판정을 한 트랜잭션으로 반영한다.
     *
     * @param evaluatedDate 처음 만드는 이슈의 영업일
     * @throws RunLostException 실행이 중단 처리돼 쓰지 못했을 때
     */
    @Transactional
    public void apply(IssueStage stage, String sourceRef, Map<IssueType, Verdict> verdicts, LocalDate evaluatedDate,
            RunContext run) {
        applyAll(stage, List.of(new IssueUnit(sourceRef, verdicts)), evaluatedDate, run);
    }

    /**
     * 여러 단위의 판정을 한 트랜잭션으로 반영한다. 기존 이슈는 한 번에 읽고, 새 이슈는 단위 순서, 유형 순서로
     * 만든다.
     *
     * @param evaluatedDate 처음 만드는 이슈의 영업일
     * @throws RunLostException 실행이 중단 처리돼 쓰지 못했을 때
     */
    @Transactional
    public void applyAll(IssueStage stage, List<IssueUnit> units, LocalDate evaluatedDate, RunContext run) {
        hooks.beforeIssueWrite(run.runId());
        guard.requireOwned(run);
        Map<IssueKey, ReconciliationIssue> issues = new HashMap<>();
        for (List<String> batch : SqlBatches.split(units.stream().map(IssueUnit::sourceRef).distinct().toList())) {
            repository.findByStageAndSourceRefIn(stage, batch)
                    .forEach(issue -> issues.put(new IssueKey(issue.sourceRef(), issue.issueType()), issue));
        }
        units.forEach(unit -> unit.verdicts().forEach((type, verdict) -> {
            IssueKey key = new IssueKey(unit.sourceRef(), type);
            ReconciliationIssue issue = issues.get(key);
            switch (verdict) {
                case Verdict.Raise raise -> {
                    if (issue == null) {
                        issues.put(key, repository.save(ReconciliationIssue.raise(stage, unit.sourceRef(), type,
                                raise, evaluatedDate, clock.instant())));
                    } else {
                        issue.observe(raise, clock.instant());
                    }
                }
                case Verdict.Clear clear -> {
                    if (issue != null) {
                        issue.resolve(clear.resolutionRef(), clock.instant());
                    }
                }
            }
        }));
    }

    /** 상충 이슈의 detail에는 달랐던 필드 이름만 남긴다. 값은 넣지 않는다. */
    static String conflictDetail(List<String> differing) {
        return differing.isEmpty() ? null : String.join(", ", differing);
    }

    /**
     * 적재 중 상충한 행의 SOURCE_CONFLICT를 없을 때만 만든다. 호출자의 청크 트랜잭션에 참여하며,
     * 실행 소유 확인은 호출자가 그 트랜잭션의 맨 앞에서 이미 했다.
     *
     * @param provider 결제사가 없는 상충(입금 파일)은 null
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordConflict(IssueStage stage, String sourceRef, Long expectedAmount, Long actualAmount,
            String detail, String provider, LocalDate date, RunContext run) {
        if (repository.findByStageAndSourceRefAndIssueType(stage, sourceRef, IssueType.SOURCE_CONFLICT).isPresent()) {
            return;
        }
        Verdict.Raise conflict = new Verdict.Raise(IssueStatus.OPEN, expectedAmount, actualAmount, detail, provider,
                null);
        repository.save(ReconciliationIssue.raise(stage, sourceRef, IssueType.SOURCE_CONFLICT, conflict, date,
                clock.instant()));
    }
}
