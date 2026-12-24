package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import java.time.Clock;
import java.time.LocalDate;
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

    /**
     * 단위 하나의 판정을 한 트랜잭션으로 반영한다.
     *
     * @param evaluatedDate 처음 만드는 이슈의 영업일
     * @throws RunLostException 실행이 중단 처리돼 쓰지 못했을 때
     */
    @Transactional
    public void apply(IssueStage stage, String sourceRef, Map<IssueType, Verdict> verdicts, LocalDate evaluatedDate,
            RunContext run) {
        hooks.beforeIssueWrite(run.runId());
        guard.requireOwned(run);
        verdicts.forEach((type, verdict) -> {
            switch (verdict) {
                case Verdict.Raise raise -> repository.findByStageAndSourceRefAndIssueType(stage, sourceRef, type)
                        .ifPresentOrElse(issue -> issue.observe(raise, clock.instant()),
                                () -> repository.save(ReconciliationIssue.raise(stage, sourceRef, type, raise,
                                        evaluatedDate, clock.instant())));
                case Verdict.Clear clear -> repository.findByStageAndSourceRefAndIssueType(stage, sourceRef, type)
                        .ifPresent(issue -> issue.resolve(clear.resolutionRef(), clock.instant()));
            }
        });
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
