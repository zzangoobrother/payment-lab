package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.IssueClosure;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.IssueClosureRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 이슈 수동 종결(4c 설계 5.6): 대상 상태, 대사와의 배타, 종결한 뒤의 대사. */
class IssueCloseServiceTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    IssueCloseService service;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    IssueClosureRepository closures;
    @Autowired
    ReconcileJob job;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementProperties properties;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    /** 붙잡은 대사를 푸는 신호. 테스트가 실패해도 스레드가 남지 않게 끝날 때 모두 연다. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void shutdown() {
        release.countDown();
        pool.shutdownNow();
    }

    private long save(String sourceRef, IssueStatus status) {
        ReconciliationIssue issue = ReconciliationIssue.raise(IssueStage.AUTHORIZATION, sourceRef,
                IssueType.AMOUNT_MISMATCH,
                new Verdict.Raise(status == IssueStatus.WAITING ? status : IssueStatus.OPEN, 10_000L, 9_000L,
                        "차이", "A", 1L), DAY, testTime.now());
        if (status == IssueStatus.RESOLVED) {
            issue.resolve("TX:1", testTime.now());
        }
        if (status == IssueStatus.CLOSED) {
            issue.closeManually("CLOSURE:0", testTime.now());
        }
        return issues.save(issue).id();
    }

    private ReconciliationIssue issue(long id) {
        return issues.findById(id).orElseThrow();
    }

    private List<String> reconcileRunStatuses() {
        return jdbcTemplate.queryForList(
                "SELECT status FROM settlement_job_run WHERE job_type = 'RECONCILE' ORDER BY id", String.class);
    }

    /** 다른 스레드에서 대사를 시작해 첫 이슈를 쓰기 직전에 붙잡는다. */
    private Future<JobRunSummary> holdReconcile() throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                held.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());
        Future<JobRunSummary> running = pool.submit(() -> job.run(DAY, "ops", "테스트"));
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
        return running;
    }

    @Test
    void closesOpenIssueWithClosureRow() {
        long id = save("AUTH:A:R-1", IssueStatus.OPEN);
        testTime.advance(Duration.ofHours(1));
        Instant now = testTime.now();

        IssueClosure closure = service.close(id, "결제사 확인 완료", null, "op-kim");

        assertThat(closures.findByIssueIdInOrderById(List.of(id))).singleElement().satisfies(saved -> {
            assertThat(saved.id()).isEqualTo(closure.id());
            assertThat(saved.issueId()).isEqualTo(id);
            assertThat(saved.expectedAmount()).isEqualTo(10_000L);
            assertThat(saved.actualAmount()).isEqualTo(9_000L);
            assertThat(saved.reason()).isEqualTo("결제사 확인 완료");
            assertThat(saved.adjustmentId()).isNull();
            assertThat(saved.closedBy()).isEqualTo("op-kim");
            assertThat(saved.closedAt()).isEqualTo(now);
        });
        assertThat(issue(id)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
            assertThat(issue.resolvedAt()).isEqualTo(now);
            assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:" + closure.id());
        });
    }

    @Test
    void rejectsWaitingResolvedClosedAndUnknown() {
        for (IssueStatus status : List.of(IssueStatus.WAITING, IssueStatus.RESOLVED, IssueStatus.CLOSED)) {
            long id = save("AUTH:A:" + status, status);

            assertThatThrownBy(() -> service.close(id, "사유", null, "op")).isInstanceOf(IssueNotOpenException.class);
            assertThat(issue(id).status()).isEqualTo(status);
        }
        assertThatThrownBy(() -> service.close(999_999, "사유", null, "op"))
                .isInstanceOf(IssueNotFoundException.class);
        assertThat(closures.count()).isZero();
    }

    @Test
    void unknownAdjustmentRefIsRejected() {
        long id = save("AUTH:A:R-1", IssueStatus.OPEN);

        assertThatThrownBy(() -> service.close(id, "사유", "ADJ-NONE", "op"))
                .isInstanceOf(AdjustmentNotFoundException.class);

        assertThat(issue(id).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(closures.count()).isZero();
    }

    @Test
    void closeIsRejectedWhileReconcileRuns() throws Exception {
        long id = save("AUTH:A:R-1", IssueStatus.OPEN);
        Future<JobRunSummary> running = holdReconcile();

        assertThatThrownBy(() -> service.close(id, "사유", null, "op"))
                .isInstanceOf(SettlementJobRunningException.class);

        assertThat(issue(id).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(closures.count()).isZero();
        release.countDown();
        assertThat(running.get(10, TimeUnit.SECONDS).status()).isEqualTo(JobRunStatus.SUCCEEDED);
    }

    @Test
    void expiredReconcileIsAbandonedThenCloseSucceeds() throws Exception {
        long id = save("AUTH:A:R-1", IssueStatus.OPEN);
        Future<JobRunSummary> running = holdReconcile();
        testTime.advance(properties.job().lease());

        service.close(id, "사유", null, "op");

        assertThat(reconcileRunStatuses()).containsExactly("ABANDONED");
        assertThat(issue(id).status()).isEqualTo(IssueStatus.CLOSED);
        release.countDown();
        assertThatThrownBy(() -> running.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(RunLostException.class);
    }

    @Test
    void leaseThatExpiresWhileWaitingForTheLockCountsAsExpired() throws Exception {
        long id = save("AUTH:A:R-1", IssueStatus.OPEN);
        Future<JobRunSummary> running = holdReconcile();
        List<Future<IssueClosure>> closing = new ArrayList<>();

        // 종결이 잠금을 기다리는 동안에만 lease가 지난다
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.queryForList("SELECT id FROM settlement_job_lock WHERE id = 1 FOR UPDATE");
            closing.add(pool.submit(() -> service.close(id, "사유", null, "op")));
            awaitLockWait("settlement_job_lock");
            testTime.advance(properties.job().lease());
        });

        closing.getFirst().get(10, TimeUnit.SECONDS);
        assertThat(reconcileRunStatuses()).containsExactly("ABANDONED");
        assertThat(issue(id).status()).isEqualTo(IssueStatus.CLOSED);
        release.countDown();
        assertThatThrownBy(() -> running.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(RunLostException.class);
    }

    @Test
    void closedNotDepositedStaysClosedAfterFullDeposit() {
        paidPayment("O-1");
        submitJob.run(DAY, "A", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        for (String provider : List.of("A", "B")) {
            importJob.run(JobType.IMPORT_TRANSACTIONS, DAY, provider, "ops", "테스트");
            importJob.run(JobType.IMPORT_PAYOUTS, DAY, provider, "ops", "테스트");
            importJob.run(JobType.IMPORT_ACQUISITIONS, DAY, provider, "ops", "테스트");
        }
        String groupId = jdbcTemplate.queryForObject("SELECT payout_group_id FROM payout_record", String.class);
        // 지급 예정일(D+2)이 지난다
        testTime.advance(Duration.ofDays(2));
        job.run(DAY, "ops", "테스트");
        ReconciliationIssue notDeposited = issues.findByStageAndSourceRefAndIssueType(IssueStage.DEPOSIT,
                SourceRef.of("PAYOUT", "A", groupId), IssueType.NOT_DEPOSITED).orElseThrow();
        assertThat(notDeposited.status()).isEqualTo(IssueStatus.OPEN);
        IssueClosure closure = service.close(notDeposited.id(), "별도 입금 확인", null, "op");

        LocalDate today = DAY.plusDays(3);
        importJob.upload(SourceType.DEPOSITS, "BANK-001", today,
                DepositFile.of("BANK-001", today).row("BT-1", "A:" + groupId, 78_800).build(), "ops", "테스트");
        JobRunSummary summary = job.run(DAY, "ops", "테스트");

        assertThat(summary.counts()).containsEntry("payoutGroups", 1L).containsEntry("deposits", 1L);
        assertThat(issue(notDeposited.id())).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
            assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:" + closure.id());
        });
    }

    @Test
    void closedSourceConflictStaysClosedOnReimport() {
        assertThat(mockGateway.authorizeStatus("R-1", 10_000, "mock-approve", testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofDays(1));
        byte[] file = mockGateway.settlementFile("transactions", DAY);
        byte[] changed = CsvTamper.of(file).replace(row -> true, amount("12000")).build();
        upload(file);
        upload(changed);
        ReconciliationIssue conflict = conflicts().getFirst();
        IssueClosure closure = service.close(conflict.id(), "결제사 정정 확인", null, "op");

        upload(changed);
        job.run(DAY, "ops", "테스트");

        // 대사가 만드는 파일 도착 이슈 말고 상충 이슈는 늘지 않는다
        assertThat(conflicts()).hasSize(1);
        assertThat(conflicts()).singleElement().satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
            assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:" + closure.id());
        });
    }

    private static UnaryOperator<List<String>> amount(String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(copy.indexOf("10000"), value);
            return copy;
        };
    }

    private void upload(byte[] content) {
        importJob.upload(SourceType.TRANSACTIONS, "A", DAY, content, "ops", "테스트");
    }

    private List<ReconciliationIssue> conflicts() {
        return issues.findAll().stream()
                .filter(issue -> issue.issueType() == IssueType.SOURCE_CONFLICT)
                .toList();
    }

    private static void awaitLockWait(String table) {
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate root = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (root.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = ?""", Long.class,
                MYSQL.getDatabaseName(), table) < 1) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("5초 안에 잠금 대기가 관측되지 않았다: " + table);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("폴링 중 인터럽트되었다", e);
            }
        }
    }
}
