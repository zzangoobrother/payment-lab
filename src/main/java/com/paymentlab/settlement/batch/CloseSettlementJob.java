package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.CloseChunkWriter;
import com.paymentlab.settlement.application.CloseFinisher;
import com.paymentlab.settlement.application.ClosePreparer;
import com.paymentlab.settlement.application.JobMode;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.RunContext;
import com.paymentlab.settlement.application.RunGuard;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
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
import java.util.Optional;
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
        return execute(request, mode, () -> { });
    }

    /**
     * 읽어 둔 미완료 회차를 이어 가기만 한다(4d 설계 5.3). 그 사이 회차가 포기됐거나 다른 회차로 바뀌었으면 실행
     * 기록을 만들지 않고 새 회차도 준비하지 않은 채 빈 값을 돌려준다.
     *
     * @param businessDate 읽었던 회차의 영업일
     * @throws com.paymentlab.settlement.application.SettlementJobRunningException 배타인 작업이 실행 중일 때
     */
    public Optional<JobRunSummary> resume(long settlementRunId, LocalDate businessDate, String triggeredBy,
            String reason) {
        JobRequest request = new JobRequest(JobType.CLOSE_SETTLEMENT, businessDate, SCOPE, triggeredBy, reason);
        try {
            return Optional.of(execute(request, JobMode.SYNC, () -> {
                // 작업 시작 잠금 아래다. 여기를 지나면 실행이 끝날 때까지 회차가 포기되지 않는다
                boolean same = settlementRuns.findPrepared()
                        .filter(prepared -> prepared.id() == settlementRunId)
                        .isPresent();
                if (!same) {
                    throw new PreparedRunGoneException();
                }
            }));
        } catch (PreparedRunGoneException e) {
            return Optional.empty();
        } catch (SettlementCloseInProgressException e) {
            // 이 호출의 영업일은 읽었던 회차의 것이므로, 다른 영업일의 회차가 그 자리를 대신했다는 뜻이다
            return Optional.empty();
        }
    }

    private JobRunSummary execute(JobRequest request, JobMode mode, Runnable startCheck) {
        // 확정할 것이 없으면 null로 남는다
        AtomicReference<Long> settlementRunId = new AtomicReference<>();
        return runner.run(request, mode, startCheck, run -> {
            // 시작 트랜잭션이 끝나지 않은 회차의 영업일이 같음을 보장했다
            Long id = settlementRuns.findPrepared()
                    .map(prepared -> continuePrepared(run, prepared))
                    .orElseGet(() -> prepare(run, request.businessDate()));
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
    private long continuePrepared(RunContext run, SettlementRun prepared) {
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

    /** 이어 가려던 회차가 사라졌다. 시작 트랜잭션을 롤백시키는 신호다. */
    private static final class PreparedRunGoneException extends RuntimeException {
    }
}
