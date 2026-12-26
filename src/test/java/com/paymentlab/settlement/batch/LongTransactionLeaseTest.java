package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.settlement.application.CloseEvaluator;
import com.paymentlab.settlement.application.ClosePreparer;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.IssueClosure;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 준비와 청크 트랜잭션이 lease보다 길어도 살아 있는 마감이 중단 처리되지 않는다(5c 설계 5.6).
 * <p>
 * 경쟁 명령은 수동 종결이다. 만료 실행의 중단 처리를 그대로 커밋하기 때문이다. 종결이 잠금에서 멈춘 것을 확인한 뒤
 * 마감을 진행시키고, 마감의 트랜잭션이 커밋되면 종결이 끝나기를 기다려 순서를 고정한다.
 */
class LongTransactionLeaseTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = LedgerRows.AMOUNT;

    @Autowired
    CloseSettlementJob job;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ClosePreparer preparer;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    SettlementProperties properties;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    CloseEvaluator evaluator;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    /** 마감의 트랜잭션 중에 시작한 수동 종결. */
    private final AtomicReference<Future<IssueClosure>> closing = new AtomicReference<>();

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    /** 지급 그룹 하나를 D+1에 대사까지 마친다. payoutExtra가 0이 아니면 지급 예정이 어긋나 그룹이 제외된다. */
    private void reconciledGroup(long payoutExtra) {
        LedgerRows rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
        long transactions = rows.file("TRANSACTIONS", "A", "LOADED");
        long acquisitions = rows.file("ACQUISITIONS", "A", "LOADED");
        Card card = rows.card("A");
        rows.transaction(transactions, card, AMOUNT);
        rows.acquired(acquisitions, card, AMOUNT, "G-1");
        rows.payout(rows.file("PAYOUTS", "A", "LOADED"), "A", "G-1", AMOUNT - 150 + payoutExtra, 150);
        testTime.advance(Duration.ofDays(1));
        reconcileJob.run(DAY, "ops", "테스트");
    }

    /** 마감과 무관한 OPEN 이슈. */
    private long unrelatedIssue() {
        return issues.save(ReconciliationIssue.raise(IssueStage.AUTHORIZATION, "AUTH:A:UNRELATED",
                IssueType.AMOUNT_MISMATCH,
                new Verdict.Raise(IssueStatus.OPEN, 10_000L, 9_000L, "차이", "A", 1L), DAY, testTime.now())).id();
    }

    /** 시계를 lease보다 뒤로 옮기고, 다른 스레드의 수동 종결이 table의 잠금을 기다리게 한다. */
    private void outliveLease(long issueId, String table) {
        testTime.advance(properties.job().lease().plusMinutes(1));
        closing.set(pool.submit(() -> closeService.close(issueId, "결제사 확인", null, "op")));
        awaitLockWait(table);
    }

    private void awaitClose() {
        try {
            closing.get().get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("수동 종결이 끝나지 않았다", e);
        }
    }

    private void assertCloseSurvived(long issueId) {
        assertThat(issues.findById(issueId).orElseThrow().status()).isEqualTo(IssueStatus.CLOSED);
        assertThat(jdbcTemplate.queryForList("SELECT status FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT'", String.class)).containsExactly("SUCCEEDED");
    }

    @Test
    void prepareOutlivingItsLeaseStaysRunning() {
        reconciledGroup(0);
        long issueId = unrelatedIssue();
        doAnswer(invocation -> {
            outliveLease(issueId, "settlement_job_lock");
            return null;
        }).when(hooks).beforeClosePrepareCommit(any());
        doAnswer(invocation -> {
            awaitClose();
            return null;
        }).when(hooks).afterClosePrepared(anyLong());

        JobRunSummary summary = job.run(DAY, "closer", "일일 마감");

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertCloseSurvived(issueId);
    }

    /** 확정할 것이 없는 준비 뒤에는 훅이 없으므로, 준비를 직접 부르고 종결을 기다린 뒤 실행을 끝낸다. */
    @Test
    void prepareWithNothingToCloseRenewsToo() {
        reconciledGroup(100);
        long issueId = unrelatedIssue();
        doAnswer(invocation -> {
            Object evaluation = invocation.callRealMethod();
            outliveLease(issueId, "settlement_job_lock");
            return evaluation;
        }).when(evaluator).evaluate(any());
        JobRequest request = new JobRequest(JobType.CLOSE_SETTLEMENT, DAY, "*", "closer", "일일 마감");

        JobRunSummary summary = runner.run(request, run -> {
            assertThat(preparer.prepare(run, DAY).settlementRunId()).isNull();
            awaitClose();
        });

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertCloseSurvived(issueId);
    }

    /** 청크는 작업 시작 잠금을 쥐지 않으므로 종결은 만료로 보이는 실행 행의 잠금을 기다린다. */
    @Test
    void chunkOutlivingItsLeaseStaysRunning() {
        reconciledGroup(0);
        long issueId = unrelatedIssue();
        doAnswer(invocation -> {
            outliveLease(issueId, "settlement_job_run");
            return null;
        }).when(hooks).beforeCloseChunkCommit(anyLong(), anyInt());
        doAnswer(invocation -> {
            awaitClose();
            return null;
        }).when(hooks).afterCloseChunkCommitted(anyLong(), anyInt());

        JobRunSummary summary = job.run(DAY, "closer", "일일 마감");

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertCloseSurvived(issueId);
    }

    /** 잠금 대기가 실제로 생길 때까지 본다. 시간으로 순서를 맞추지 않는다. */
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
