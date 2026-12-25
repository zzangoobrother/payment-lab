package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.support.AsyncRuns;
import com.paymentlab.support.IntegrationTest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 정산 작업의 배타, lease, 실행 소유 확인을 실제 MySQL에서 검증한다. 모든 대기는 5초로 제한한다. */
@ExtendWith(OutputCaptureExtension.class)
class SettlementJobRunnerTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 15);

    @Autowired
    SettlementJobRunner runner;
    @Autowired
    RunGuard guard;
    @Autowired
    SettlementJobRunRepository repository;
    @Autowired
    SettlementProperties properties;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    SettlementAsyncExecutor asyncExecutor;
    @Autowired
    JobStartLock jobStartLock;
    @Autowired
    SettlementRunRepository settlementRuns;
    @Autowired
    Clock clock;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<CountDownLatch> releases = new ArrayList<>();

    @AfterEach
    void releaseHeldRuns() throws InterruptedException {
        releases.forEach(CountDownLatch::countDown);
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());
    }

    @Test
    void sameTypeAndScopeConflictsEvenOnDifferentBusinessDates() throws Exception {
        HeldRun first = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));

        assertThatThrownBy(() -> runner.run(
                new JobRequest(JobType.IMPORT_TRANSACTIONS, DAY.plusDays(1), "A", "ops", "재실행"), run -> { }))
                .isInstanceOf(SettlementJobRunningException.class);

        assertThat(runCount()).isEqualTo(1);
        first.finish();
        // 앞선 실행이 끝나면 다시 시작할 수 있다
        assertThat(runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }).status())
                .isEqualTo(JobRunStatus.SUCCEEDED);
    }

    @Test
    void differentScopeOrTypeRunsTogether() throws Exception {
        HeldRun transactionsA = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));
        HeldRun transactionsB = hold(request(JobType.IMPORT_TRANSACTIONS, "B"));
        HeldRun acquisitionsA = hold(request(JobType.IMPORT_ACQUISITIONS, "A"));

        assertThat(statusCount("RUNNING")).isEqualTo(3);

        transactionsA.finish();
        transactionsB.finish();
        acquisitionsA.finish();
        assertThat(statusCount("SUCCEEDED")).isEqualTo(3);
    }

    @Test
    void reconcileExcludesAndIsExcludedByEverything() throws Exception {
        HeldRun reconcile = hold(request(JobType.RECONCILE, "*"));
        for (JobType type : JobType.values()) {
            String scope = type == JobType.RECONCILE ? "*" : "A";
            assertThatThrownBy(() -> runner.run(request(type, scope), run -> { }))
                    .as("대사 중 %s", type)
                    .isInstanceOf(SettlementJobRunningException.class);
        }
        reconcile.finish();

        for (JobType type : List.of(JobType.SUBMIT_ACQUISITION, JobType.IMPORT_TRANSACTIONS,
                JobType.IMPORT_ACQUISITIONS)) {
            HeldRun other = hold(request(type, "A"));
            assertThatThrownBy(() -> runner.run(request(JobType.RECONCILE, "*"), run -> { }))
                    .as("%s 중 대사", type)
                    .isInstanceOf(SettlementJobRunningException.class);
            other.finish();
        }
    }

    @Test
    void expiredLeaseIsAbandonedAndNewRunStarts() throws Exception {
        HeldRun first = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));
        Duration lease = properties.job().lease();

        testTime.advance(lease.minusSeconds(1));
        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }))
                .isInstanceOf(SettlementJobRunningException.class);
        assertThat(column(first.runId(), "status")).isEqualTo("RUNNING");

        // lease_until ≤ now 경계: 정확히 lease가 지난 시각부터 중단된 실행으로 본다
        testTime.advance(Duration.ofSeconds(1));
        HeldRun second = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));

        assertThat(column(first.runId(), "status")).isEqualTo("ABANDONED");
        assertThat(time(first.runId(), "finished_at")).isEqualTo(utc(testTime.now()));
        assertThat(column(second.runId(), "status")).isEqualTo("RUNNING");
        assertThat(time(second.runId(), "lease_until")).isEqualTo(utc(testTime.now().plus(lease)));

        first.release();
        assertThatThrownBy(first::await).hasCauseInstanceOf(RunLostException.class);
        second.finish();
    }

    @Test
    void bodyFailureMarksFailedWithCountsSoFarAndRethrows() {
        AtomicLong runId = new AtomicLong();
        IllegalStateException failure = new IllegalStateException("본문 실패");

        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            runId.set(run.runId());
            commitCounts(run, "processed", 2);
            testTime.advance(Duration.ofSeconds(3));
            throw failure;
        })).isSameAs(failure);

        assertThat(column(runId.get(), "status")).isEqualTo("FAILED");
        assertThat(column(runId.get(), "summary")).isEqualTo("{\"processed\":2}");
        assertThat(time(runId.get(), "finished_at")).isEqualTo(utc(testTime.now()));
    }

    @Test
    void failedRunLogsCauseWithoutMessageOrStack(CapturedOutput output) {
        AtomicLong runId = new AtomicLong();
        IllegalStateException failure = new IllegalStateException("secret-value-1",
                new SQLException("secret-value-2", "23000", 1062));

        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            runId.set(run.runId());
            throw failure;
        })).isSameAs(failure);

        assertThat(output.getAll().lines().filter(line -> line.contains("정산 실행이 실패했습니다")))
                .singleElement().asString()
                .contains("WARN", "runId=" + runId.get(), "jobType=IMPORT_TRANSACTIONS", "businessDate=" + DAY,
                        "scope=A", "exception=IllegalStateException", "sqlState=23000", "errorCode=1062");
        assertThat(output.getAll()).doesNotContain("secret-value");
    }

    @Test
    void failureToRecordFailureIsLoggedWithoutMessageOrStack(CapturedOutput output) {
        // FAILED로 바꾸는 갱신만 실패시킨다
        jdbcTemplate.execute("ALTER TABLE settlement_job_run ADD CONSTRAINT chk_test_no_failed"
                + " CHECK (status <> 'FAILED')");
        try {
            assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
                throw new IllegalStateException("본문 실패");
            })).hasMessage("본문 실패");
        } finally {
            jdbcTemplate.execute("ALTER TABLE settlement_job_run DROP CHECK chk_test_no_failed");
        }

        assertThat(output.getAll().lines().filter(line -> line.contains("정산 실행의 실패 기록에 실패했습니다")))
                .singleElement().asString()
                .contains("WARN", "runId=", "exception=", "errorCode=3819");
        // 예외를 통째로 넘기면 다음 줄에 예외 메시지와 스택이 붙는다
        assertThat(output.getAll()).doesNotContain("\tat com.paymentlab.settlement.application.SettlementJobRunner");
    }

    @Test
    void abandonedRunKeepsLastCommittedCountsAndGetsFinishedAt() throws Exception {
        List<String> callbacks = new ArrayList<>();
        HeldRun first = hold(request(JobType.IMPORT_TRANSACTIONS, "A"),
                run -> commitCounts(run, "processed", 5), run -> { }, run -> callbacks.add("called"));

        testTime.advance(properties.job().lease());
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });
        Instant abandonedAt = testTime.now();

        assertThat(column(first.runId(), "status")).isEqualTo("ABANDONED");
        assertThat(column(first.runId(), "summary")).isEqualTo("{\"processed\":5}");
        assertThat(time(first.runId(), "finished_at")).isEqualTo(utc(abandonedAt));

        // 뒤늦게 정상 종료하려 해도 콜백을 부르지 않고 기록도 바꾸지 않는다
        testTime.advance(Duration.ofSeconds(3));
        first.release();
        assertThatThrownBy(first::await).hasCauseInstanceOf(RunLostException.class);
        assertThat(callbacks).isEmpty();
        assertThat(column(first.runId(), "status")).isEqualTo("ABANDONED");
        assertThat(time(first.runId(), "finished_at")).isEqualTo(utc(abandonedAt));
    }

    @Test
    void rolledBackWriteDoesNotLeaveItsCountsEvenAfterFailedFinish() {
        AtomicLong runId = new AtomicLong();

        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            runId.set(run.runId());
            commitCounts(run, "processed", 5);
            tx().executeWithoutResult(status -> {
                guard.requireOwned(run);
                run.counters().add("processed", 3);
                guard.saveProgress(run);
                throw new IllegalStateException("커밋 전 실패");
            });
        })).isInstanceOf(IllegalStateException.class).hasMessage("커밋 전 실패");

        assertThat(column(runId.get(), "status")).isEqualTo("FAILED");
        assertThat(column(runId.get(), "summary")).isEqualTo("{\"processed\":5}");
    }

    @Test
    void successCallbackAndSucceededCommitTogether() {
        AtomicLong runId = new AtomicLong();

        JobRunSummary summary = runner.run(request(JobType.RECONCILE, "*"), run -> runId.set(run.runId()), run -> {
            insertImportFile("ok");
            run.counters().add("reconciled", 1);
            // 콜백의 쓰기와 성공 표시는 아직 커밋 전이라 다른 연결에서 보이지 않는다
            assertThat(inOtherThread(() -> column(run.runId(), "status"))).isEqualTo("RUNNING");
            assertThat(inOtherThread(this::importFileCount)).isZero();
        });

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).containsExactly(Map.entry("reconciled", 1L));
        assertThat(column(runId.get(), "status")).isEqualTo("SUCCEEDED");
        assertThat(column(runId.get(), "summary")).isEqualTo("{\"reconciled\":1}");
        assertThat(importFileCount()).isEqualTo(1);

        AtomicLong failedRunId = new AtomicLong();
        IllegalStateException failure = new IllegalStateException("콜백 실패");
        assertThatThrownBy(() -> runner.run(request(JobType.RECONCILE, "*"),
                run -> failedRunId.set(run.runId()), run -> {
                    insertImportFile("rolled-back");
                    run.counters().add("reconciled", 1);
                    throw failure;
                })).isSameAs(failure);

        assertThat(column(failedRunId.get(), "status")).isEqualTo("FAILED");
        assertThat(column(failedRunId.get(), "summary")).isNull();
        assertThat(importFileCount()).isEqualTo(1);
    }

    @Test
    void summaryAndOperatorAndReasonAreStored() {
        Instant startedAt = testTime.now();

        JobRunSummary summary = runner.run(
                new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "operator-1", "일일 청구"), run -> {
                    run.counters().add("submitted", 3);
                    run.counters().add("skipped", 1);
                    run.counters().add("submitted", 1);
                    testTime.advance(Duration.ofSeconds(2));
                });

        assertThat(summary.jobType()).isEqualTo(JobType.SUBMIT_ACQUISITION);
        assertThat(summary.businessDate()).isEqualTo(DAY);
        assertThat(summary.scope()).isEqualTo("A");
        assertThat(summary.counts()).containsExactly(Map.entry("submitted", 4L), Map.entry("skipped", 1L));
        long id = summary.runId();
        assertThat(column(id, "job_type")).isEqualTo("SUBMIT_ACQUISITION");
        assertThat(column(id, "business_date")).isEqualTo("2026-12-15");
        assertThat(column(id, "scope")).isEqualTo("A");
        assertThat(column(id, "triggered_by")).isEqualTo("operator-1");
        assertThat(column(id, "reason")).isEqualTo("일일 청구");
        assertThat(column(id, "summary")).isEqualTo("{\"submitted\":4,\"skipped\":1}");
        assertThat(time(id, "started_at")).isEqualTo(utc(startedAt));
        assertThat(time(id, "finished_at")).isEqualTo(utc(testTime.now()));
    }

    @Test
    void lastSuccessfulStartIgnoresFailedRunsAndOtherTypes() {
        assertThat(repository.lastSuccessfulStart(JobType.RECONCILE)).isEmpty();

        runner.run(request(JobType.RECONCILE, "*"), run -> { });
        testTime.advance(Duration.ofMinutes(1));
        Instant lastSuccess = testTime.now();
        runner.run(request(JobType.RECONCILE, "*"), run -> { });
        testTime.advance(Duration.ofMinutes(1));
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });
        assertThatThrownBy(() -> runner.run(request(JobType.RECONCILE, "*"), run -> {
            throw new IllegalStateException("실패");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(repository.lastSuccessfulStart(JobType.RECONCILE)).contains(lastSuccess);
    }

    @Test
    void abandonedRunFailsGuardAndWritesNothing() throws Exception {
        HeldRun first = hold(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }, run ->
                tx().executeWithoutResult(status -> {
                    guard.requireOwned(run);
                    insertImportFile("late");
                }), run -> { });

        testTime.advance(properties.job().lease());
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });
        Instant abandonedAt = testTime.now();
        testTime.advance(Duration.ofSeconds(3));

        first.release();
        assertThatThrownBy(first::await).hasCauseInstanceOf(RunLostException.class);
        assertThat(importFileCount()).isZero();
        assertThat(column(first.runId(), "status")).isEqualTo("ABANDONED");
        assertThat(time(first.runId(), "finished_at")).isEqualTo(utc(abandonedAt));
    }

    @Test
    void abandonedRunThatThrowsIsNotMarkedFailed() throws Exception {
        IllegalStateException failure = new IllegalStateException("뒤늦은 실패");
        HeldRun first = hold(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }, run -> {
            throw failure;
        }, run -> { });

        testTime.advance(properties.job().lease());
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });

        first.release();
        assertThatThrownBy(first::await).hasCause(failure);
        assertThat(column(first.runId(), "status")).isEqualTo("ABANDONED");
    }

    @Test
    void guardExtendsLease() {
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            testTime.advance(Duration.ofMinutes(7));
            tx().executeWithoutResult(status -> guard.requireOwned(run));

            assertThat(time(run.runId(), "lease_until"))
                    .isEqualTo(utc(testTime.now().plus(properties.job().lease())));
        });
    }

    @Test
    void concurrentStartsOfSameJobInsertOneRunningRow() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        CountDownLatch release = newRelease();
        List<Future<JobRunSummary>> futures = new ArrayList<>();
        // 잠금 행을 테스트가 먼저 쥐어, 두 시작 트랜잭션이 확실히 겹친 상태에서 풀리게 한다
        tx().executeWithoutResult(status -> {
            jdbcTemplate.queryForList("SELECT id FROM settlement_job_lock WHERE id = 1 FOR UPDATE");
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> await(release));
                }));
            }
            awaitLockWaits("settlement_job_lock", 2);
        });

        // 진 쪽이 먼저 끝난다. 이긴 쪽은 본문에서 붙잡혀 있다
        awaitAnyDone(futures);
        assertThat(statusCount("RUNNING")).isEqualTo(1);
        assertThat(runCount()).isEqualTo(1);
        release.countDown();

        int succeeded = 0;
        int rejected = 0;
        for (Future<JobRunSummary> future : futures) {
            try {
                future.get(5, TimeUnit.SECONDS);
                succeeded++;
            } catch (ExecutionException e) {
                assertThat(e.getCause()).isInstanceOf(SettlementJobRunningException.class);
                rejected++;
            }
        }
        assertThat(succeeded).isEqualTo(1);
        assertThat(rejected).isEqualTo(1);
    }

    @Test
    void closeSettlementExcludesAndIsExcludedByEverything() throws Exception {
        HeldRun close = hold(request(JobType.CLOSE_SETTLEMENT, "*"));
        for (JobType type : JobType.values()) {
            assertThatThrownBy(() -> runner.run(request(type, "A"), run -> { }))
                    .as("마감 중 %s", type)
                    .isInstanceOf(SettlementJobRunningException.class);
        }
        close.finish();

        for (JobType type : List.of(JobType.SUBMIT_ACQUISITION, JobType.IMPORT_TRANSACTIONS,
                JobType.IMPORT_ACQUISITIONS, JobType.IMPORT_PAYOUTS, JobType.IMPORT_DEPOSITS, JobType.RECONCILE)) {
            HeldRun other = hold(request(type, "A"));
            assertThatThrownBy(() -> runner.run(request(JobType.CLOSE_SETTLEMENT, "*"), run -> { }))
                    .as("%s 중 마감", type)
                    .isInstanceOf(SettlementJobRunningException.class);
            other.finish();
        }
    }

    @Test
    void preparedRunBlocksSubmitImportAndReconcile() {
        long settlementRunId = insertPreparedRun(DAY);
        // lease가 지난 실행. 거부된 시작은 중단 처리도 남기지 않는다
        jdbcTemplate.update("INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until,"
                + " triggered_by, reason, started_at) VALUES ('CLOSE_SETTLEMENT', ?, '*', 'RUNNING', ?, 'ops',"
                + " '테스트', ?)", DAY, utc(testTime.now()), utc(testTime.now()));

        for (JobType type : List.of(JobType.SUBMIT_ACQUISITION, JobType.IMPORT_TRANSACTIONS,
                JobType.IMPORT_ACQUISITIONS, JobType.IMPORT_PAYOUTS, JobType.IMPORT_DEPOSITS, JobType.RECONCILE)) {
            assertThatThrownBy(() -> runner.run(request(type, "A"), run -> { }))
                    .as("%s", type)
                    .isInstanceOfSatisfying(SettlementCloseInProgressException.class, e -> {
                        assertThat(e.settlementRunId()).isEqualTo(settlementRunId);
                        assertThat(e.businessDate()).isEqualTo(DAY);
                    });
        }

        assertThat(runCount()).isEqualTo(1);
        assertThat(statusCount("RUNNING")).isEqualTo(1);
    }

    @Test
    void preparedRunAllowsCloseOfItsDateOnly() {
        insertPreparedRun(DAY);

        assertThatThrownBy(() -> runner.run(
                new JobRequest(JobType.CLOSE_SETTLEMENT, DAY.plusDays(1), "*", "ops", "테스트"), run -> { }))
                .isInstanceOf(SettlementCloseInProgressException.class);
        assertThat(runCount()).isZero();
        assertThat(runner.run(request(JobType.CLOSE_SETTLEMENT, "*"), run -> { }).status())
                .isEqualTo(JobRunStatus.SUCCEEDED);
    }

    @Test
    void startCheckFailureLeavesNoRunRowAndNoAbandonment() {
        // lease가 지난 실행. 시작이 거부되면 중단 처리도 남지 않는다
        jdbcTemplate.update("INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until,"
                + " triggered_by, reason, started_at) VALUES ('IMPORT_TRANSACTIONS', ?, 'A', 'RUNNING', ?, 'ops',"
                + " '테스트', ?)", DAY, utc(testTime.now()), utc(testTime.now()));
        AtomicBoolean entered = new AtomicBoolean();

        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"),
                () -> {
                    throw new IllegalStateException("시작 확인 실패");
                },
                run -> entered.set(true), run -> { }))
                .isInstanceOf(IllegalStateException.class).hasMessage("시작 확인 실패");

        assertThat(entered).isFalse();
        assertThat(runCount()).isEqualTo(1);
        assertThat(statusCount("RUNNING")).isEqualTo(1);
    }

    @Test
    void startCheckRunsAfterExclusionChecks() throws Exception {
        AtomicBoolean checked = new AtomicBoolean();
        Runnable startCheck = () -> checked.set(true);
        HeldRun held = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));

        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), startCheck,
                run -> { }, run -> { }))
                .isInstanceOf(SettlementJobRunningException.class);
        assertThat(checked).isFalse();
        held.finish();

        // 미완료 회차 검사도 앞선다
        insertPreparedRun(DAY);
        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), startCheck,
                run -> { }, run -> { }))
                .isInstanceOf(SettlementCloseInProgressException.class);
        assertThat(checked).isFalse();

        jdbcTemplate.update("DELETE FROM settlement_run");
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), startCheck, run -> { }, run -> { });
        assertThat(checked).isTrue();
    }

    @Test
    void failedRunRecordsCodeByExceptionType() {
        Map<RuntimeException, String> cases = new LinkedHashMap<>();
        cases.put(new SettlementSourceUnavailableException("A", SourceType.TRANSACTIONS, DAY, "HTTP_STATUS"),
                "SETTLEMENT_SOURCE_UNAVAILABLE");
        cases.put(new SourceFileRejectedException(RejectReason.HEADER_MISMATCH), "SOURCE_FILE_REJECTED");
        cases.put(new SettlementCloseNotReadyException(Set.of(Unmet.values()[0])), "SETTLEMENT_CLOSE_NOT_READY");
        cases.put(new IllegalStateException("그 밖의 실패"), "INTERNAL_ERROR");

        cases.forEach((failure, code) -> {
            AtomicLong runId = new AtomicLong();
            assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
                runId.set(run.runId());
                throw failure;
            })).isSameAs(failure);
            assertThat(column(runId.get(), "status")).isEqualTo("FAILED");
            assertThat(column(runId.get(), "failure_code")).as("%s", failure.getClass()).isEqualTo(code);
        });
    }

    @Test
    void succeededAndAbandonedRunsHaveNoFailureCode() throws Exception {
        long succeeded = runner.run(request(JobType.IMPORT_TRANSACTIONS, "B"), run -> { }).runId();
        HeldRun abandoned = hold(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }, run -> {
            run.failures().add(new FailureNote(DAY, "TOO_LARGE", null, FailureNote.Phase.LOAD));
            throw new SourceFileRejectedException(RejectReason.TOO_LARGE);
        }, run -> { });
        testTime.advance(properties.job().lease());
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });
        abandoned.release();
        assertThatThrownBy(abandoned::await).hasCauseInstanceOf(SourceFileRejectedException.class);

        assertThat(column(abandoned.runId(), "status")).isEqualTo("ABANDONED");
        for (long id : List.of(succeeded, abandoned.runId())) {
            assertThat(column(id, "failure_code")).isNull();
            assertThat(column(id, "failure_detail")).isNull();
        }
    }

    @Test
    void failureDetailIsWrittenOnlyForFileCodesAndNeverHoldsTheExceptionMessage() {
        FailureNote note = new FailureNote(DAY, "TOO_LARGE", null, FailureNote.Phase.LOAD);
        String marker = "SECRET-MARKER";
        long internal = failWith(note, new IllegalStateException(marker));
        long notReady = failWith(note, new SettlementCloseNotReadyException(Set.of(Unmet.values()[0])));
        long unavailable = failWith(note,
                new SettlementSourceUnavailableException(marker, SourceType.TRANSACTIONS, DAY, marker));
        long rejected = failWith(note, new SourceFileRejectedException(RejectReason.TOO_LARGE));

        assertThat(column(internal, "failure_detail")).isNull();
        assertThat(column(notReady, "failure_detail")).isNull();
        assertThat(column(unavailable, "failure_detail")).isEqualTo(note.text());
        assertThat(column(rejected, "failure_detail")).isEqualTo(note.text());
        assertThat(jdbcTemplate.queryForList("SELECT * FROM settlement_job_run").toString())
                .doesNotContain(marker);
    }

    @Test
    void failureNoteTextOmitsAbsentFileAndLoadPhaseAndSanitizesReason() {
        LocalDate date = LocalDate.of(2026, 12, 23);

        assertThat(new FailureNote(date, "TOO_LARGE", null, FailureNote.Phase.LOAD).text())
                .isEqualTo("date=2026-12-23 reason=TOO_LARGE");
        assertThat(new FailureNote(date, "MERCHANT_MISMATCH", 12L, FailureNote.Phase.PRECOMPLETION).text())
                .isEqualTo("date=2026-12-23 reason=MERCHANT_MISMATCH file=12 phase=PRECOMPLETION");
        assertThat(new FailureNote(date, "A".repeat(40), 3L, FailureNote.Phase.REVALIDATION).text())
                .isEqualTo("date=2026-12-23 reason=" + "A".repeat(40) + " file=3 phase=REVALIDATION");
        for (String reason : new String[] {"x y", "lower", "", "A".repeat(41), null}) {
            assertThat(new FailureNote(date, reason, null, FailureNote.Phase.LOAD).text())
                    .as("%s", reason)
                    .isEqualTo("date=2026-12-23 reason=OTHER");
        }
    }

    @Test
    void failureDetailDropsNotesThatWouldExceed255Chars() {
        LocalDate date = LocalDate.of(2026, 12, 23);
        // 32자 노트 일곱 개는 구분자를 더해 230자다
        FailureNote note = new FailureNote(date, "TOO_LARGE", null, FailureNote.Phase.LOAD);
        // 24자 노트는 구분자를 더해 정확히 255자가 된다
        FailureNote shortest = new FailureNote(date, "A", null, FailureNote.Phase.LOAD);
        String seven = String.join(";", Collections.nCopies(7, note.text()));

        assertThat(new RunFailures().detail()).isNull();

        RunFailures fits = new RunFailures();
        Collections.nCopies(7, note).forEach(fits::add);
        fits.add(shortest);
        assertThat(fits.detail()).isEqualTo(seven + ";" + shortest.text()).hasSize(255);

        RunFailures overflows = new RunFailures();
        Collections.nCopies(7, note).forEach(overflows::add);
        overflows.add(note);
        // 앞에서 하나를 버렸으면 뒤의 짧은 노트도 싣지 않는다
        overflows.add(shortest);
        assertThat(overflows.detail()).isEqualTo(seven);
    }

    @Test
    void asyncReturnsRunningAndFinishesOnTheExecutor() throws Exception {
        CountDownLatch release = newRelease();
        AtomicBoolean daemon = new AtomicBoolean();
        Thread caller = Thread.currentThread();
        AtomicBoolean onCaller = new AtomicBoolean(true);

        JobRunSummary summary = runAsync(runner, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            daemon.set(Thread.currentThread().isDaemon());
            onCaller.set(Thread.currentThread() == caller);
            await(release);
            run.counters().add("processed", 3);
        });

        assertThat(summary.status()).isEqualTo(JobRunStatus.RUNNING);
        assertThat(summary.jobType()).isEqualTo(JobType.IMPORT_TRANSACTIONS);
        assertThat(summary.businessDate()).isEqualTo(DAY);
        assertThat(summary.scope()).isEqualTo("A");
        assertThat(summary.counts()).isEmpty();
        assertThat(column(summary.runId(), "status")).isEqualTo("RUNNING");

        release.countDown();
        awaitStatus(summary.runId(), "SUCCEEDED");
        assertThat(column(summary.runId(), "summary")).isEqualTo("{\"processed\":3}");
        assertThat(daemon).isTrue();
        assertThat(onCaller).isFalse();
    }

    @Test
    void asyncBusyCreatesNoRunRow() throws Exception {
        SettlementAsyncExecutor single = new SettlementAsyncExecutor(1);
        SettlementJobRunner small = new SettlementJobRunner(repository, guard, jobStartLock, settlementRuns,
                properties, clock, transactionManager, single);
        CountDownLatch release = newRelease();
        JobRunSummary first = runAsync(small, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> await(release));
        AtomicBoolean entered = new AtomicBoolean();

        assertThatThrownBy(() -> runAsync(small, request(JobType.IMPORT_TRANSACTIONS, "B"), run -> entered.set(true)))
                .isInstanceOf(SettlementAsyncBusyException.class);
        assertThat(runCount()).isEqualTo(1);
        assertThat(entered).isFalse();

        release.countDown();
        awaitStatus(first.runId(), "SUCCEEDED");
        // 실행 행이 끝난 직후에는 아직 여유를 놓기 전일 수 있어 받아들여질 때까지 다시 낸다
        AtomicLong second = new AtomicLong();
        poll(() -> {
            try {
                second.set(runAsync(small, request(JobType.IMPORT_TRANSACTIONS, "B"), run -> { }).runId());
                return true;
            } catch (SettlementAsyncBusyException e) {
                return false;
            }
        }, "앞의 실행이 끝난 뒤의 수락");
        awaitStatus(second.get(), "SUCCEEDED");
        assertThat(runCount()).isEqualTo(2);
        AsyncRuns.awaitIdle(single, 1);
    }

    @Test
    void asyncReleasesItsSlotWhenStartFails() throws Exception {
        HeldRun held = hold(request(JobType.IMPORT_TRANSACTIONS, "A"));

        for (int i = 0; i < properties.job().asyncThreads(); i++) {
            assertThatThrownBy(() -> runAsync(runner, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }))
                    .isInstanceOf(SettlementJobRunningException.class);
            // 시작 확인이 Error를 던져도 같다
            assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "B"), JobMode.ASYNC, () -> {
                throw new AssertionError("시작 확인 실패");
            }, run -> { }, run -> { })).hasMessage("시작 확인 실패");
        }
        assertThat(runCount()).isEqualTo(1);

        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());
        JobRunSummary accepted = runAsync(runner, request(JobType.IMPORT_TRANSACTIONS, "B"), run -> { });
        awaitStatus(accepted.runId(), "SUCCEEDED");
        held.finish();
    }

    @Test
    void asyncBodyFailureIsRecordedAndReleasesTheSlot(CapturedOutput output) throws Exception {
        List<Long> failed = new ArrayList<>();
        for (Throwable failure : List.of(new SettlementCloseNotReadyException(Set.of(Unmet.values()[0])),
                new AssertionError("secret-value"))) {
            JobRunSummary summary = runAsync(runner, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
                if (failure instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) failure;
            });
            assertThat(summary.status()).isEqualTo(JobRunStatus.RUNNING);
            awaitStatus(summary.runId(), "FAILED");
            failed.add(summary.runId());
            AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());
        }

        assertThat(column(failed.get(0), "failure_code")).isEqualTo("SETTLEMENT_CLOSE_NOT_READY");
        assertThat(column(failed.get(1), "failure_code")).isEqualTo("INTERNAL_ERROR");
        // 실행기 밖으로 나간 예외는 스레드의 기본 처리기가 메시지와 스택을 찍는다
        assertThat(output.getAll()).doesNotContain("secret-value", "Exception in thread");
    }

    @Test
    void asyncRunThatLostOwnershipOnlyWarns(CapturedOutput output) throws Exception {
        CountDownLatch release = newRelease();
        JobRunSummary lost = runAsync(runner, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            await(release);
            tx().executeWithoutResult(status -> {
                guard.requireOwned(run);
                insertImportFile("late");
            });
        });
        testTime.advance(properties.job().lease());
        runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { });

        release.countDown();
        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());

        assertThat(column(lost.runId(), "status")).isEqualTo("ABANDONED");
        assertThat(importFileCount()).isZero();
        assertThat(output.getAll().lines().filter(line -> line.contains("runId=" + lost.runId())))
                .singleElement().asString()
                .contains("WARN", "비동기 정산 실행의 소유를 잃었습니다");
    }

    @Test
    void executorReturnsTheSlotWhenItRejectsTheTask() {
        SettlementAsyncExecutor single = new SettlementAsyncExecutor(1);
        single.shutdown();
        assertThat(single.tryReserve()).isTrue();

        assertThatThrownBy(() -> single.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);

        assertThat(single.tryReserve()).isTrue();
        single.release();

        // 실행 행을 만든 뒤에 거부되면 그 행은 RUNNING으로 남지 않는다
        SettlementJobRunner rejected = new SettlementJobRunner(repository, guard, jobStartLock, settlementRuns,
                properties, clock, transactionManager, single);
        assertThatThrownBy(() -> runAsync(rejected, request(JobType.IMPORT_TRANSACTIONS, "A"), run -> { }))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(jdbcTemplate.queryForMap("SELECT status, failure_code FROM settlement_job_run"))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", "INTERNAL_ERROR");
        // 여유는 한 번만 돌아온다
        assertThat(single.tryReserve()).isTrue();
        assertThat(single.tryReserve()).isFalse();
    }

    private static JobRunSummary runAsync(SettlementJobRunner target, JobRequest request, Consumer<RunContext> body) {
        return target.run(request, JobMode.ASYNC, () -> { }, body, run -> { });
    }

    private void awaitStatus(long runId, String status) {
        poll(() -> status.equals(column(runId, "status")), "실행 " + runId + "의 상태 " + status);
    }

    private long failWith(FailureNote note, RuntimeException failure) {
        AtomicLong runId = new AtomicLong();
        assertThatThrownBy(() -> runner.run(request(JobType.IMPORT_TRANSACTIONS, "A"), run -> {
            runId.set(run.runId());
            run.failures().add(note);
            throw failure;
        })).isSameAs(failure);
        return runId.get();
    }

    private long insertPreparedRun(LocalDate businessDate) {
        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, item_count, prepared_by,"
                + " prepare_reason, prepared_at) VALUES (?, 1, 'PREPARED', 0, 'ops', '테스트', ?)", businessDate,
                utc(testTime.now()));
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM settlement_run", Long.class);
    }

    private static JobRequest request(JobType type, String scope) {
        return new JobRequest(type, DAY, scope, "ops", "테스트");
    }

    /** 본문이 쓰기 트랜잭션 하나를 커밋한다. */
    private void commitCounts(RunContext run, String key, long n) {
        tx().executeWithoutResult(status -> {
            guard.requireOwned(run);
            run.counters().add(key, n);
            guard.saveProgress(run);
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    private CountDownLatch newRelease() {
        CountDownLatch release = new CountDownLatch(1);
        releases.add(release);
        return release;
    }

    private HeldRun hold(JobRequest request) throws InterruptedException {
        return hold(request, run -> { }, run -> { }, run -> { });
    }

    /** 다른 스레드에서 실행을 시작해 본문 중간에 붙잡는다. before와 after는 붙잡기 전후에 본문이 할 일이다. */
    private HeldRun hold(JobRequest request, Consumer<RunContext> before, Consumer<RunContext> after,
            Consumer<RunContext> onSuccess) throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = newRelease();
        AtomicLong runId = new AtomicLong();
        Future<JobRunSummary> future = pool.submit(() -> runner.run(request, run -> {
            runId.set(run.runId());
            before.accept(run);
            entered.countDown();
            await(release);
            after.accept(run);
        }, onSuccess));
        assertThat(entered.await(5, TimeUnit.SECONDS)).as("본문 진입: %s", request).isTrue();
        return new HeldRun(runId.get(), release, future);
    }

    private record HeldRun(long runId, CountDownLatch latch, Future<JobRunSummary> future) {

        void release() {
            latch.countDown();
        }

        JobRunSummary await() throws Exception {
            return future.get(5, TimeUnit.SECONDS);
        }

        void finish() throws Exception {
            release();
            assertThat(await().status()).isEqualTo(JobRunStatus.SUCCEEDED);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("재개 신호 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private <T> T inOtherThread(java.util.concurrent.Callable<T> callable) {
        try {
            return pool.submit(callable).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitAnyDone(List<Future<JobRunSummary>> futures) {
        poll(() -> futures.stream().anyMatch(Future::isDone), "먼저 끝나는 요청");
    }

    private static void awaitLockWaits(String table, int expected) {
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate root = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        poll(() -> root.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = ?""", Long.class,
                MYSQL.getDatabaseName(), table) >= expected, table + " 잠금 대기 " + expected + "건");
    }

    private static void poll(java.util.function.BooleanSupplier condition, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("5초 안에 관측되지 않았다: " + description);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("폴링 중 인터럽트되었다", e);
            }
        }
    }

    private void insertImportFile(String hashSeed) {
        jdbcTemplate.update("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at)
                VALUES ('TRANSACTION', 'A', ?, ?, 'x', 0, 0, 0, 0, 'PROCESSING', 'FINAL', 'ops', ?)""",
                DAY, hashSeed, utc(testTime.now()));
    }

    private int importFileCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM import_file", Integer.class);
    }

    private int runCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_job_run", Integer.class);
    }

    private int statusCount(String status) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_job_run WHERE status = ?",
                Integer.class, status);
    }

    private String column(long runId, String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM settlement_job_run WHERE id = ?",
                String.class, runId);
    }

    private LocalDateTime time(long runId, String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM settlement_job_run WHERE id = ?",
                LocalDateTime.class, runId);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
