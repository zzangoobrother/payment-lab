package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.CloseChunkWriter;
import com.paymentlab.settlement.application.CloseFinisher;
import com.paymentlab.settlement.application.ClosePreparer;
import com.paymentlab.settlement.application.JobMode;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.RunContext;
import com.paymentlab.settlement.application.RunGuard;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.domain.TargetKind;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 영업일 마감 작업(CLOSE_SETTLEMENT, 4c 설계 5.3). 준비, 청크, 확정의 순서로 돈다. 끝나지 않은 회차가 있으면 선행
 * 조건과 준비를 건너뛰고 그 회차가 고정한 대상과 정책으로 이어 간다.
 */
@Component
public class CloseSettlementJob {

    private static final String SCOPE = "*";

    private final SettlementJobRunner runner;
    private final RunGuard guard;
    private final ClosePreparer preparer;
    private final CloseChunkWriter chunkWriter;
    private final CloseFinisher finisher;
    private final SettlementRunRepository settlementRuns;
    private final SettlementRunTargetRepository targets;
    private final SettlementHooks hooks;
    private final TransactionTemplate resumeTx;

    public CloseSettlementJob(SettlementJobRunner runner, RunGuard guard, ClosePreparer preparer,
            CloseChunkWriter chunkWriter, CloseFinisher finisher, SettlementRunRepository settlementRuns,
            SettlementRunTargetRepository targets, SettlementHooks hooks,
            PlatformTransactionManager transactionManager) {
        this.runner = runner;
        this.guard = guard;
        this.preparer = preparer;
        this.chunkWriter = chunkWriter;
        this.finisher = finisher;
        this.settlementRuns = settlementRuns;
        this.targets = targets;
        this.hooks = hooks;
        this.resumeTx = new TransactionTemplate(transactionManager);
    }

    public JobRunSummary run(LocalDate businessDate, String triggeredBy, String reason) {
        return run(businessDate, triggeredBy, reason, JobMode.SYNC);
    }

    public JobRunSummary run(LocalDate businessDate, String triggeredBy, String reason, JobMode mode) {
        JobRequest request = new JobRequest(JobType.CLOSE_SETTLEMENT, businessDate, SCOPE, triggeredBy, reason);
        // 확정할 것이 없으면 null로 남는다
        AtomicReference<Long> settlementRunId = new AtomicReference<>();
        return runner.run(request, mode, () -> { }, run -> {
            // 시작 트랜잭션이 끝나지 않은 회차의 영업일이 같음을 보장했다
            Long id = settlementRuns.findPrepared()
                    .map(prepared -> resume(run, prepared))
                    .orElseGet(() -> prepare(run, businessDate));
            if (id == null) {
                return;
            }
            settlementRunId.set(id);
            for (int chunkIndex = 0; chunkWriter.writeNext(run, id, chunkIndex) > 0; chunkIndex++) {
                hooks.afterCloseChunkCommitted(id, chunkIndex);
            }
        }, run -> {
            if (settlementRunId.get() == null) {
                run.counters().add("lines", 0);
            } else {
                finisher.finish(run, settlementRunId.get());
            }
        });
    }

    private Long prepare(RunContext run, LocalDate businessDate) {
        Long id = preparer.prepare(run, businessDate).settlementRunId();
        if (id != null) {
            hooks.afterClosePrepared(id);
        }
        return id;
    }

    /** 첫 청크 전에 준비 때와 같은 요약 키를 저장해, 그 뒤에 죽은 실행의 기록에도 회차 ID가 남게 한다. */
    private long resume(RunContext run, SettlementRun prepared) {
        resumeTx.executeWithoutResult(status -> {
            guard.requireOwned(run);
            List<SettlementRunTarget> all = targets.findByRunIdOrderById(prepared.id());
            List<SettlementRunTarget> groups = all.stream()
                    .filter(target -> target.kind() == TargetKind.GROUP)
                    .toList();
            long included = groups.stream()
                    .filter(target -> target.disposition() == TargetDisposition.INCLUDED)
                    .count();
            run.counters().add("settlementRunId", prepared.id());
            run.counters().add("revision", prepared.revision());
            run.counters().add("candidates", groups.size());
            run.counters().add("included", included);
            run.counters().add("excluded", groups.size() - included);
            run.counters().add("adjustments", all.size() - groups.size());
            guard.saveProgress(run);
        });
        return prepared.id();
    }
}
