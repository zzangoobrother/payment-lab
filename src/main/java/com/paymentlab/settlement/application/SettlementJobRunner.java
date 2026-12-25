package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementJobRun;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 정산 작업을 실행 기록으로 감싸 돌린다(설계 5.8). 시작과 종료는 각각 별도 트랜잭션이고 본문은 트랜잭션 밖에서 돈다.
 * 잠금 순서는 settlement_job_lock → settlement_job_run → 그 밖의 settlement 행이다.
 */
@Service
public class SettlementJobRunner {

    private static final Logger log = LoggerFactory.getLogger(SettlementJobRunner.class);

    private final SettlementJobRunRepository repository;
    private final RunGuard guard;
    private final JobStartLock jobStartLock;
    private final SettlementRunRepository settlementRuns;
    private final SettlementProperties properties;
    private final Clock clock;
    private final SettlementAsyncExecutor asyncExecutor;
    private final TransactionTemplate startTx;
    private final TransactionTemplate finishTx;

    public SettlementJobRunner(SettlementJobRunRepository repository, RunGuard guard, JobStartLock jobStartLock,
            SettlementRunRepository settlementRuns, SettlementProperties properties, Clock clock,
            PlatformTransactionManager transactionManager, SettlementAsyncExecutor asyncExecutor) {
        this.asyncExecutor = asyncExecutor;
        this.repository = repository;
        this.guard = guard;
        this.jobStartLock = jobStartLock;
        this.settlementRuns = settlementRuns;
        this.properties = properties;
        this.clock = clock;
        this.startTx = new TransactionTemplate(transactionManager);
        // 잠금 행을 얻은 뒤의 읽기가 앞선 시작의 커밋을 보고, 간격 잠금을 남기지 않게 한다
        this.startTx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        this.finishTx = new TransactionTemplate(transactionManager);
    }

    @Transactional(propagation = Propagation.NEVER)
    public JobRunSummary run(JobRequest request, Consumer<RunContext> body) {
        return run(request, body, context -> { });
    }

    @Transactional(propagation = Propagation.NEVER)
    public JobRunSummary run(JobRequest request, Consumer<RunContext> body,
            Consumer<RunContext> onSuccessInFinishTx) {
        return run(request, () -> { }, body, onSuccessInFinishTx);
    }

    @Transactional(propagation = Propagation.NEVER)
    public JobRunSummary run(JobRequest request, Runnable startCheck, Consumer<RunContext> body,
            Consumer<RunContext> onSuccessInFinishTx) {
        return run(request, JobMode.SYNC, startCheck, body, onSuccessInFinishTx);
    }

    /**
     * 시작 트랜잭션은 어느 방식이든 호출한 스레드에서 돈다. {@link JobMode#ASYNC}면 본문과 종료·실패 기록을 비동기
     * 실행기에 넘기고 곧바로 RUNNING 요약(빈 건수)을 돌려준다. 본문의 실패는 실행 기록에만 남는다.
     *
     * @param startCheck          시작 트랜잭션 안에서 배타 검사와 미완료 회차 검사 뒤, 실행 행을 넣기 전에 돈다. 던지면
     *                            실행 행도 만료 실행의 중단 처리도 남지 않는다
     * @param body                본문. 처리 건수는 run.counters()에 쌓는다
     * @param onSuccessInFinishTx 성공 표시와 같은 트랜잭션에서 할 일
     * @throws SettlementAsyncBusyException 비동기 실행기에 여유가 없을 때. 실행 행을 만들지 않는다
     * @throws SettlementJobRunningException 배타 관계인 작업이 실행 중일 때
     * @throws SettlementCloseInProgressException 끝나지 않은 마감 회차가 있어 시작할 수 없을 때
     * @throws RunLostException              동기 실행이 중단 처리돼 종료를 기록하지 못했을 때
     */
    @Transactional(propagation = Propagation.NEVER)
    public JobRunSummary run(JobRequest request, JobMode mode, Runnable startCheck, Consumer<RunContext> body,
            Consumer<RunContext> onSuccessInFinishTx) {
        if (mode == JobMode.SYNC) {
            return complete(begin(request, startCheck), body, onSuccessInFinishTx);
        }
        // 여유는 시작 트랜잭션 전에 잡는다. 실행 행을 만든 뒤에 거절하면 돌지 않을 행이 RUNNING으로 남는다
        if (!asyncExecutor.tryReserve()) {
            throw new SettlementAsyncBusyException();
        }
        RunContext context;
        try {
            context = begin(request, startCheck);
        } catch (RuntimeException | Error e) {
            asyncExecutor.release();
            throw e;
        }
        // 여기부터 여유는 실행기가 놓는다
        try {
            asyncExecutor.execute(() -> completeInBackground(context, body, onSuccessInFinishTx));
        } catch (RuntimeException | Error e) {
            // 맡기지 못한 실행이 RUNNING으로 남지 않게 한다. 여유는 실행기가 이미 놓았다
            markFailed(context, e);
            throw e;
        }
        return summary(context, JobRunStatus.RUNNING, Map.of());
    }

    private RunContext begin(JobRequest request, Runnable startCheck) {
        long runId = startTx.execute(status -> start(request, startCheck));
        return new RunContext(runId, request, new RunCounters());
    }

    private JobRunSummary complete(RunContext context, Consumer<RunContext> body,
            Consumer<RunContext> onSuccessInFinishTx) {
        try {
            body.accept(context);
            Map<String, Long> counts = finishTx.execute(status -> succeed(context, onSuccessInFinishTx));
            return summary(context, JobRunStatus.SUCCEEDED, counts);
        } catch (RunLostException e) {
            throw e;
        } catch (RuntimeException | Error e) {
            markFailed(context, e);
            throw e;
        }
    }

    /** 응답을 받을 곳이 없으므로 예외를 밖으로 내보내지 않는다. */
    private void completeInBackground(RunContext context, Consumer<RunContext> body,
            Consumer<RunContext> onSuccessInFinishTx) {
        try {
            complete(context, body, onSuccessInFinishTx);
        } catch (RunLostException e) {
            log.warn("비동기 정산 실행의 소유를 잃었습니다: runId={}", context.runId());
        } catch (RuntimeException | Error e) {
            // markFailed가 로그와 실행 기록을 남겼다
        }
    }

    private static JobRunSummary summary(RunContext context, JobRunStatus status, Map<String, Long> counts) {
        JobRequest request = context.request();
        return new JobRunSummary(context.runId(), request.type(), request.businessDate(), request.scope(), status,
                counts);
    }

    private long start(JobRequest request, Runnable startCheck) {
        Instant now = jobStartLock.acquireAndAbandonExpired();
        boolean conflict = repository.findByStatus(JobRunStatus.RUNNING).stream()
                .anyMatch(run -> run.conflictsWith(request.type(), request.scope()));
        if (conflict) {
            throw new SettlementJobRunningException(request);
        }
        requireNoOtherPreparedClose(request);
        startCheck.run();
        return repository.save(SettlementJobRun.start(request.type(), request.businessDate(), request.scope(),
                request.triggeredBy(), request.reason(), now.plus(properties.job().lease()), now)).id();
    }

    /**
     * 끝나지 않은 마감 회차가 있으면 그 영업일의 마감만 시작할 수 있다(4c 설계 5.3). 던지면 시작 트랜잭션이 롤백돼
     * 실행 행도 만료 실행의 중단 처리도 남지 않는다.
     */
    private void requireNoOtherPreparedClose(JobRequest request) {
        settlementRuns.findPrepared()
                .filter(run -> request.type() != JobType.CLOSE_SETTLEMENT
                        || !run.businessDate().equals(request.businessDate()))
                .ifPresent(run -> {
                    throw new SettlementCloseInProgressException(run.id(), run.businessDate());
                });
    }

    private Map<String, Long> succeed(RunContext context, Consumer<RunContext> onSuccessInFinishTx) {
        guard.requireOwned(context);
        onSuccessInFinishTx.accept(context);
        guard.saveProgress(context);
        repository.findForUpdateById(context.runId()).orElseThrow().succeed(now());
        return context.counters().snapshot();
    }

    /** 요약은 건드리지 않는다. 메모리의 건수에는 롤백된 몫이 섞여 있을 수 있다. */
    private void markFailed(RunContext context, Throwable cause) {
        long runId = context.runId();
        JobRequest request = context.request();
        // 예외 메시지와 스택에는 외부 ID나 금액이 섞일 수 있어 남기지 않는다
        log.warn("정산 실행이 실패했습니다: runId={} jobType={} businessDate={} scope={} exception={}{}",
                runId, request.type(), request.businessDate(), request.scope(), cause.getClass().getSimpleName(),
                SqlFailureSummary.of(cause));
        try {
            RunFailureCode code = RunFailureCode.of(cause);
            String detail = code.hasDetail() ? context.failures().detail() : null;
            finishTx.executeWithoutResult(status -> repository.findForUpdateById(runId)
                    .filter(SettlementJobRun::isRunning)
                    .ifPresent(run -> run.fail(now(), code.name(), detail)));
        } catch (RuntimeException e) {
            // 원래 예외를 가리지 않는다. 실행은 RUNNING으로 남고 lease가 지나면 ABANDONED가 된다
            log.warn("정산 실행의 실패 기록에 실패했습니다: runId={} exception={}{}",
                    runId, e.getClass().getSimpleName(), SqlFailureSummary.of(e));
            cause.addSuppressed(e);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
