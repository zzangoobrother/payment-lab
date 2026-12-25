package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.application.AdjustmentService;
import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementCloseAborter;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
import com.paymentlab.settlement.application.SettlementCloseNotReadyException;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.application.SnapshotHash;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.ExclusionReason;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.domain.TargetKind;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import com.paymentlab.settlement.infrastructure.SnapshotReader;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.MockGatewayClient;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.SourceFileFixtures;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 마감 작업(4c 설계 5.3): 확정과 해시, 중단 뒤 재실행, 포기, 마감한 그룹의 정책 고정(T10, T11-a). */
@TestPropertySource(properties = "settlement.close.chunk-size=1")
class CloseSettlementJobTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** 원천 파일의 컬럼 위치. */
    private static final int AMOUNT_COLUMN = 4;
    private static final int MERCHANT_REQUEST_ID_COLUMN = 2;
    private static final int PAYOUT_GROUP_ID_IN_ACQUISITIONS = 9;
    private static final int PAYOUT_GROUP_ID_IN_PAYOUTS = 0;
    private static final int NET_COLUMN = 3;
    private static final int HEADER_COMPLETENESS = 4;

    @Autowired
    CloseSettlementJob job;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementCloseAborter aborter;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    AdjustmentService adjustmentService;
    @Autowired
    FeePolicyRegistrar registrar;
    @Autowired
    CancelService cancelService;
    @Autowired
    SnapshotReader snapshotReader;
    @Autowired
    PayoutGroupFactsReader payoutGroupFacts;
    @Autowired
    SettlementRunRepository runs;
    @Autowired
    SettlementRunTargetRepository targets;
    @Autowired
    SettlementItemRepository items;
    @Autowired
    SettlementAdjustmentRepository adjustments;
    @Autowired
    JsonMapper jsonMapper;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SourceFileParser parser;

    /** 결제를 마친 뒤의 결제·포인트 행. 대사와 마감은 이를 바꾸지 않는다. */
    private LedgerSnapshot ledger;

    @AfterEach
    void commonChecks() {
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
        if (ledger != null) {
            LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(ledger);
        }
        routePolicies.restoreSeed();
    }

    /** A의 구성 거래가 되는 첫 결제. */
    private long firstPaymentOfA;

    // ---- 준비 ----

    private MockGatewayClient mock(String provider) {
        return "A".equals(provider) ? mockGateway : mockGatewayB;
    }

    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        return paymentService.pay(command("PAY-" + orderRef, orderRef, amount, "mock-approve")).view().paymentId();
    }

    /** A는 PDF 예시(100,000 + 110,000, 취소 30,000), B는 80,000원 한 건. D에 청구하고 D+1로 옮긴다. */
    private void paidAndSubmitted() {
        firstPaymentOfA = pay("O-1", 100_000);
        pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + canceled, canceled));
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        paidPayment("O-B");
        for (String provider : List.of("A", "B")) {
            submitJob.run(DAY, provider, "ops", "테스트");
        }
        testTime.advance(Duration.ofDays(1));
        ledger = LedgerSnapshot.take(jdbcTemplate);
    }

    private void upload(SourceType type, String provider, byte[] content) {
        importJob.upload(type, provider, DAY, content, "ops", "테스트");
    }

    /** 지급 예정 파일을 먼저 받아야 그 뒤의 매입 결과 파일이 FINAL이다. */
    private void importFiles(String provider, UnaryOperator<byte[]> transactionChange,
            UnaryOperator<byte[]> payoutChange, UnaryOperator<byte[]> acquisitionChange) {
        byte[] payouts = mock(provider).settlementFile("payouts", DAY);
        upload(SourceType.TRANSACTIONS, provider,
                transactionChange.apply(mock(provider).settlementFile("transactions", DAY)));
        upload(SourceType.ACQUISITIONS, provider,
                acquisitionChange.apply(mock(provider).settlementFile("acquisitions", DAY)));
        upload(SourceType.PAYOUTS, provider, payoutChange.apply(payouts));
    }

    private void importAll(String provider) {
        importFiles(provider, UnaryOperator.identity(), UnaryOperator.identity(), UnaryOperator.identity());
    }

    private void reconcile() {
        reconcileJob.run(DAY, "ops", "테스트");
    }

    /** 결제, 청구, 두 결제사의 적재와 대사까지(①~⑤). */
    private void settledDay() {
        paidAndSubmitted();
        importAll("A");
        importAll("B");
        reconcile();
    }

    private JobRunSummary close() {
        return job.run(DAY, "closer", "일일 마감");
    }

    private static UnaryOperator<List<String>> set(int column, String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(column, value);
            return copy;
        };
    }

    /** 첫 데이터 행의 금액에 100원을 더한다. */
    private static UnaryOperator<byte[]> inflateOneRow(int column) {
        return file -> {
            AtomicBoolean first = new AtomicBoolean(true);
            return CsvTamper.of(file)
                    .replace(row -> first.getAndSet(false), row -> set(column,
                            Long.toString(Long.parseLong(row.get(column)) + 100)).apply(row))
                    .build();
        };
    }

    // ---- 기대값 ----

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record"
                + " WHERE provider = ?", String.class, provider);
    }

    /** 원천 테이블에서 읽은 구성 거래를 더한다. 청구 금액과 결과 금액이 같은 정상 흐름이다. */
    private void addLines(ExpectedSnapshot expected, String provider) {
        jdbcTemplate.query("SELECT external_acquisition_id, request_id, amount FROM acquisition_record"
                + " WHERE provider = ?", rs -> {
                    expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"), "PURCHASE",
                            rs.getLong("amount"), rs.getLong("amount"), true, null);
                }, provider);
    }

    private void addGroupA(ExpectedSnapshot expected, String groupId) {
        expected.group("A", groupId, DAY.plusDays(2), "SCHEDULED", 210_000, 0, 210_000, "0.015", 3_150, 206_850,
                3_150, 210_000, 206_850, 0);
        addLines(expected, "A");
    }

    private void addGroupB(ExpectedSnapshot expected, String groupId) {
        expected.group("B", groupId, DAY.plusDays(2), "SCHEDULED", AMOUNT, 0, AMOUNT, "0.015", 1_200, 78_800, 1_200,
                AMOUNT, 78_800, 0);
        addLines(expected, "B");
    }

    /** S-3의 기대 해시: A·B 두 그룹의 1회차. */
    private String expectedHash() {
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1");
        addGroupA(expected, groupId("A"));
        addGroupB(expected, groupId("B"));
        return expected.hash();
    }

    // ---- 조회 ----

    private SettlementRun onlyRun() {
        List<SettlementRun> all = runs.findAll();
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    private SettlementRun revision(int revision) {
        return runs.findAll().stream().filter(run -> run.revision() == revision).findFirst().orElseThrow();
    }

    private SettlementRunTarget target(long runId, String provider) {
        return targets.findByRunIdOrderById(runId).stream()
                .filter(target -> provider.equals(target.provider()))
                .findFirst().orElseThrow();
    }

    private SettlementItem item(long runId, String provider) {
        return items.findByRunIdOrderById(runId).stream()
                .filter(item -> item.kind() == TargetKind.GROUP && item.provider().equals(provider))
                .findFirst().orElseThrow();
    }

    private List<String> closeRunStatuses() {
        return jdbcTemplate.queryForList("SELECT status FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT' ORDER BY id", String.class);
    }

    private Map<String, Long> lastCloseSummary() {
        String summary = jdbcTemplate.queryForObject("SELECT summary FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT' ORDER BY id DESC LIMIT 1", String.class);
        return jsonMapper.readValue(summary, new TypeReference<Map<String, Long>>() { });
    }

    /** 회차의 항목과 행 전체. 바뀌지 않았는지 비교한다. */
    private List<Map<String, Object>> storedRows(long runId) {
        List<Map<String, Object>> rows = new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT * FROM settlement_item WHERE run_id = ? ORDER BY id", runId));
        rows.addAll(jdbcTemplate.queryForList("SELECT l.* FROM settlement_item_line l"
                + " JOIN settlement_item i ON i.id = l.item_id WHERE i.run_id = ? ORDER BY l.id", runId));
        rows.addAll(jdbcTemplate.queryForList("SELECT * FROM settlement_run WHERE id = ?", runId));
        return rows;
    }

    private List<Long> closeOpenIssuesExcept(String keptType) {
        List<Long> open = jdbcTemplate.queryForList(
                "SELECT id FROM reconciliation_issue WHERE status = 'OPEN' AND issue_type <> ?", Long.class,
                keptType);
        open.forEach(id -> closeService.close(id, "결제사 확인", null, "op"));
        return open;
    }

    private Map<String, Long> fullSummary(long runId, long lines) {
        return Map.of("settlementRunId", runId, "revision", 1L, "candidates", 2L, "included", 2L, "excluded", 0L,
                "adjustments", 0L, "lines", lines);
    }

    // ---- 중단 ----

    private void interruptAfterFirstChunk() {
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
    }

    /** 첫 청크가 커밋된 직후에 멈춘 마감 실행. */
    private final class HeldClose implements AutoCloseable {

        private final CountDownLatch release = new CountDownLatch(1);
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<JobRunSummary> future;

        private HeldClose() throws InterruptedException {
            CountDownLatch held = new CountDownLatch(1);
            AtomicBoolean first = new AtomicBoolean(true);
            doAnswer(invocation -> {
                if (first.compareAndSet(true, false)) {
                    held.countDown();
                    assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                }
                return null;
            }).when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
            future = executor.submit(() -> CloseSettlementJobTest.this.close());
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
        }

        /** 풀어 주고, 소유를 잃어 RunLostException으로 끝나는지 확인한다. */
        private void releaseAndAssertLost() {
            release.countDown();
            assertThatThrownBy(() -> future.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(RunLostException.class);
        }

        @Override
        public void close() {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private void expireLease() {
        testTime.advance(Duration.ofMinutes(11));
    }

    // ---- 시나리오 ----

    @Test
    void resumeContinuesOnlyTheGivenPreparedRun() {
        settledDay();
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        long runId = onlyRun().id();

        assertThat(job.resume(runId + 1, DAY, "closer", "이어 가기")).isEmpty();
        assertThat(closeRunStatuses()).containsExactly("FAILED");

        assertThat(job.resume(runId, DAY, "closer", "이어 가기"))
                .get().extracting(JobRunSummary::status).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(onlyRun().status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(onlyRun().snapshotHash()).isEqualTo(expectedHash());

        // 확정한 회차는 더는 PREPARED가 아니다
        assertThat(job.resume(runId, DAY, "closer", "이어 가기")).isEmpty();
        assertThat(closeRunStatuses()).containsExactly("FAILED", "SUCCEEDED");
        assertThat(runs.findAll()).hasSize(1);
    }

    @Test
    void resumeOfRunReplacedBySameDayRunIsEmpty() {
        settledDay();
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        long first = onlyRun().id();
        aborter.abort(first, "다시 준비", "op");
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        long jobRuns = count("SELECT COUNT(*) FROM settlement_job_run");

        assertThat(job.resume(first, DAY, "closer", "이어 가기")).isEmpty();

        assertThat(revision(2).status()).isEqualTo(SettlementRunStatus.PREPARED);
        assertThat(revision(1).status()).isEqualTo(SettlementRunStatus.ABORTED);
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run")).isEqualTo(jobRuns);
        assertThat(runs.findAll()).hasSize(2);
    }

    @Test
    void resumeOfRunReplacedByOtherDayRunIsEmptyNotAFailure() {
        settledDay();
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        long first = onlyRun().id();
        aborter.abort(first, "다른 날", "op");
        // 다음 영업일의 회차를 준비해 중단한다. 대기 중인 조정이 없으므로 그 날의 결제가 필요하다
        LocalDate next = DAY.plusDays(1);
        paidPayment("O-NEXT");
        submitJob.run(next, "B", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        ledger = LedgerSnapshot.take(jdbcTemplate);
        for (JobType type : List.of(JobType.IMPORT_TRANSACTIONS, JobType.IMPORT_PAYOUTS,
                JobType.IMPORT_ACQUISITIONS)) {
            importJob.run(type, next, "B", "ops", "테스트");
        }
        reconcileJob.run(next, "ops", "테스트");
        doThrow(new IllegalStateException("중단")).doCallRealMethod().when(hooks).afterClosePrepared(anyLong());
        assertThatThrownBy(() -> job.run(next, "closer", "다음 날 마감")).hasMessage("중단");
        long jobRuns = count("SELECT COUNT(*) FROM settlement_job_run");

        assertThat(job.resume(first, DAY, "closer", "이어 가기")).isEmpty();

        SettlementRun other = runs.findPrepared().orElseThrow();
        assertThat(other.businessDate()).isEqualTo(next);
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run")).isEqualTo(jobRuns);
        assertThat(runs.findAll()).hasSize(2);
        // 뒤 검사(저장된 해시)를 위해 남은 회차를 확정한다
        assertThat(job.resume(other.id(), next, "closer", "이어 가기")).isPresent();
    }

    @Test
    void closesBothProvidersAndStoresExpectedHash() {
        settledDay();

        JobRunSummary summary = close();

        SettlementRun run = onlyRun();
        assertThat(run.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(run.revision()).isEqualTo(1);
        assertThat(run.policyVersion()).isEqualTo("1");
        assertThat(run.itemCount()).isEqualTo(2);
        assertThat(run.closedAt()).isEqualTo(testTime.now());
        SettlementItem a = item(run.id(), "A");
        assertThat(a.ourNet()).isEqualTo(210_000L);
        assertThat(a.purchaseSum()).isEqualTo(210_000L);
        assertThat(a.refundSum()).isZero();
        assertThat(a.policyVersion()).isEqualTo("1");
        assertThat(a.feeRate()).isEqualTo(new BigDecimal("0.015000"));
        assertThat(a.ourFee()).isEqualTo(3_150L);
        assertThat(a.expectedDeposit()).isEqualTo(206_850L);
        assertThat(run.snapshotHash()).isEqualTo(expectedHash());
        assertThat(summary.jobType()).isEqualTo(JobType.CLOSE_SETTLEMENT);
        assertThat(summary.scope()).isEqualTo("*");
        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).containsExactlyInAnyOrderEntriesOf(fullSummary(run.id(), 3));
        assertThat(lastCloseSummary()).isEqualTo(summary.counts());
        assertThat(closeRunStatuses()).containsExactly("SUCCEEDED");
    }

    @Test
    void resumeAfterFirstChunkGivesSameRunAndHash() {
        settledDay();
        interruptAfterFirstChunk();

        assertThatThrownBy(this::close).hasMessage("중단");

        SettlementRun prepared = onlyRun();
        assertThat(prepared.status()).isEqualTo(SettlementRunStatus.PREPARED);
        assertThat(items.findByRunIdOrderById(prepared.id())).hasSize(1);
        assertThat(closeRunStatuses()).containsExactly("FAILED");
        assertThat(lastCloseSummary()).containsEntry("settlementRunId", prepared.id()).doesNotContainKey("lines");

        JobRunSummary resumed = close();

        SettlementRun closed = onlyRun();
        assertThat(closed.id()).isEqualTo(prepared.id());
        assertThat(closed.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(items.findByRunIdOrderById(closed.id())).extracting(SettlementItem::sourceRef)
                .containsExactlyInAnyOrderElementsOf(targets.findByRunIdOrderById(closed.id()).stream()
                        .map(SettlementRunTarget::sourceRef).toList());
        assertThat(closed.snapshotHash()).isEqualTo(expectedHash());
        assertThat(resumed.counts()).containsExactlyInAnyOrderEntriesOf(fullSummary(closed.id(), 3));
    }

    @Test
    void resumeAfterAbandonedRun() throws Exception {
        settledDay();
        try (HeldClose held = new HeldClose()) {
            expireLease();

            close();

            assertThat(closeRunStatuses()).containsExactly("ABANDONED", "SUCCEEDED");
            SettlementRun run = onlyRun();
            assertThat(run.status()).isEqualTo(SettlementRunStatus.CLOSED);
            assertThat(run.snapshotHash()).isEqualTo(expectedHash());
            assertThat(items.findByRunIdOrderById(run.id())).hasSize(2);
            held.releaseAndAssertLost();
        }
    }

    enum Interruption {
        BEFORE_PREPARE_COMMIT(0), AFTER_PREPARED(0), AFTER_LAST_CHUNK(2), BEFORE_CHUNK_COMMIT(1);

        private final int itemsLeft;

        Interruption(int itemsLeft) {
            this.itemsLeft = itemsLeft;
        }
    }

    @ParameterizedTest
    @EnumSource(Interruption.class)
    void resumeFromEveryInterruptionPoint(Interruption point) {
        settledDay();
        IllegalStateException failure = new IllegalStateException("중단");
        switch (point) {
            case BEFORE_PREPARE_COMMIT -> doThrow(failure).doCallRealMethod().when(hooks).beforeClosePrepareCommit(DAY);
            case AFTER_PREPARED -> doThrow(failure).doCallRealMethod().when(hooks).afterClosePrepared(anyLong());
            case AFTER_LAST_CHUNK -> doThrow(failure).doCallRealMethod()
                    .when(hooks).afterCloseChunkCommitted(anyLong(), eq(1));
            case BEFORE_CHUNK_COMMIT -> doThrow(failure).doCallRealMethod()
                    .when(hooks).beforeCloseChunkCommit(anyLong(), eq(1));
        }

        assertThatThrownBy(this::close).hasMessage("중단");

        List<Long> preparedIds = runs.findAll().stream().map(SettlementRun::id).toList();
        assertThat(preparedIds).hasSize(point == Interruption.BEFORE_PREPARE_COMMIT ? 0 : 1);
        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(point.itemsLeft);

        close();

        SettlementRun closed = onlyRun();
        if (!preparedIds.isEmpty()) {
            assertThat(closed.id()).isEqualTo(preparedIds.getFirst());
        }
        assertThat(closed.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(closed.revision()).isEqualTo(1);
        assertThat(closed.itemCount()).isEqualTo(2);
        assertThat(closed.snapshotHash()).isEqualTo(expectedHash());
    }

    @Test
    void staleRunCannotWriteAfterNewRunClosed() throws Exception {
        settledDay();
        try (HeldClose held = new HeldClose()) {
            expireLease();
            close();
            long runId = onlyRun().id();
            List<Map<String, Object>> before = storedRows(runId);

            held.releaseAndAssertLost();

            assertThat(storedRows(runId)).isEqualTo(before);
            assertThat(closeRunStatuses()).containsExactly("ABANDONED", "SUCCEEDED");
        }
    }

    @Test
    void secondCloseWithNothingLeftCreatesNoRun() {
        settledDay();
        close();
        List<Map<String, Object>> before = storedRows(onlyRun().id());

        JobRunSummary second = close();

        assertThat(second.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(second.counts()).containsExactlyInAnyOrderEntriesOf(Map.of("candidates", 0L, "included", 0L,
                "excluded", 0L, "adjustments", 0L, "lines", 0L));
        assertThat(lastCloseSummary()).isEqualTo(second.counts());
        assertThat(storedRows(onlyRun().id())).isEqualTo(before);
    }

    @Test
    void abortedRunReleasesJobsAndItsGroupsReturn() {
        settledDay();
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        long runId = onlyRun().id();
        assertThatThrownBy(() -> submitJob.run(DAY, "A", "ops", "테스트"))
                .isInstanceOf(SettlementCloseInProgressException.class);

        aborter.abort(runId, "다시 준비", "op");

        SettlementRun aborted = onlyRun();
        assertThat(aborted.status()).isEqualTo(SettlementRunStatus.ABORTED);
        assertThat(aborted.abortedBy()).isEqualTo("op");
        assertThat(aborted.abortReason()).isEqualTo("다시 준비");
        assertThat(aborted.abortedAt()).isEqualTo(testTime.now());
        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isZero();
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isZero();
        assertThat(targets.findByRunIdOrderById(runId)).hasSize(2);

        assertThat(submitJob.run(DAY, "A", "ops", "테스트").status()).isEqualTo(JobRunStatus.SUCCEEDED);
        reconcile();
        close();

        SettlementRun second = revision(2);
        assertThat(second.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(second.itemCount()).isEqualTo(2);
        assertThat(revision(1).status()).isEqualTo(SettlementRunStatus.ABORTED);
    }

    @Test
    void abortAbandonsExpiredRunAndRejectsLiveOne() throws Exception {
        settledDay();
        try (HeldClose held = new HeldClose()) {
            long runId = onlyRun().id();
            assertThatThrownBy(() -> aborter.abort(runId, "멈춤", "op"))
                    .isInstanceOf(SettlementJobRunningException.class);
            assertThat(onlyRun().status()).isEqualTo(SettlementRunStatus.PREPARED);
            assertThat(items.findByRunIdOrderById(runId)).hasSize(1);
            expireLease();

            aborter.abort(runId, "멈춤", "op");

            assertThat(onlyRun().status()).isEqualTo(SettlementRunStatus.ABORTED);
            assertThat(closeRunStatuses()).containsExactly("ABANDONED");
            held.releaseAndAssertLost();
            assertThat(count("SELECT COUNT(*) FROM settlement_item")).isZero();
        }
    }

    @Test
    void interruptionAtAdjustmentChunkDoesNotDuplicateIt() {
        // 1회차에는 A만 있다. B의 파일은 확정한 뒤에 받는다
        paidAndSubmitted();
        importAll("A");
        reconcile();
        close();
        SettlementItem adjusted = items.findClosedGroupItem("A", groupId("A")).orElseThrow();
        adjustments.save(SettlementAdjustment.record("ADJ-1", adjusted.id(), null, -100, "입금 차이 조정", "op",
                testTime.now()));
        importAll("B");
        reconcile();
        // 그룹 청크(0) 뒤의 조정 청크(1)가 커밋된 직후 중단한다
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterCloseChunkCommitted(anyLong(), eq(1));
        assertThatThrownBy(this::close).hasMessage("중단");
        assertThat(items.findByRunIdOrderById(revision(2).id())).extracting(SettlementItem::kind)
                .containsExactly(TargetKind.GROUP, TargetKind.ADJUSTMENT);

        close();

        SettlementRun second = revision(2);
        assertThat(second.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(items.findByRunIdOrderById(second.id()))
                .extracting(SettlementItem::kind, SettlementItem::sourceRef)
                .containsExactly(tuple(TargetKind.GROUP, "PAYOUT:B:" + groupId("B")),
                        tuple(TargetKind.ADJUSTMENT, "ADJ:ADJ-1"));
        assertThat(targets.findByRunIdOrderById(second.id())).allMatch(SettlementRunTarget::processed);
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 2, "1");
        addGroupB(expected, groupId("B"));
        expected.adjustment("ADJ-1", "A", groupId("A"), null, -100, "입금 차이 조정");
        assertThat(second.snapshotHash()).isEqualTo(expected.hash());
    }

    @Test
    void excludedGroupClosesInNextRevisionAfterManualClose() {
        paidAndSubmitted();
        importAll("A");
        importFiles("B", UnaryOperator.identity(), inflateOneRow(NET_COLUMN), UnaryOperator.identity());
        reconcile();

        close();

        SettlementRun first = revision(1);
        assertThat(first.itemCount()).isEqualTo(1);
        assertThat(target(first.id(), "B").disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(target(first.id(), "B").exclusionReason()).isEqualTo(ExclusionReason.OPEN_ISSUE);
        assertThat(items.findByRunIdOrderById(first.id())).extracting(SettlementItem::provider).containsExactly("A");
        List<Map<String, Object>> before = storedRows(first.id());
        assertThat(closeOpenIssuesExcept("NONE")).hasSize(1);

        close();

        SettlementRun second = revision(2);
        assertThat(second.status()).isEqualTo(SettlementRunStatus.CLOSED);
        SettlementItem b = item(second.id(), "B");
        assertThat(b.ourNet()).isEqualTo(AMOUNT);
        assertThat(b.payoutGross()).isEqualTo(AMOUNT + 100);
        assertThat(b.closedIssueCount()).isEqualTo(1);
        assertThat(storedRows(first.id())).isEqualTo(before);
    }

    @Test
    void groupWithOpenAcquisitionIssueIsExcluded() {
        paidAndSubmitted();
        importFiles("A", UnaryOperator.identity(), UnaryOperator.identity(), inflateOneRow(AMOUNT_COLUMN));
        importAll("B");
        reconcile();
        // 함께 생긴 지급 단계 이슈는 종결해 매입 단계 이슈만 남긴다
        closeOpenIssuesExcept("ACQUISITION_AMOUNT_MISMATCH");

        close();

        assertOnlyBClosed("ACQUISITION_AMOUNT_MISMATCH", "ACQUISITION");
    }

    @Test
    void groupWithOpenAuthorizationIssueIsExcluded() {
        paidAndSubmitted();
        String authorization = requestId(firstPaymentOfA, "AUTHORIZE");
        importFiles("A", file -> CsvTamper.of(file)
                .replace(row -> row.get(MERCHANT_REQUEST_ID_COLUMN).equals(authorization),
                        set(AMOUNT_COLUMN, "100100"))
                .build(), UnaryOperator.identity(), UnaryOperator.identity());
        importAll("B");
        reconcile();

        close();

        assertOnlyBClosed("AMOUNT_MISMATCH", "AUTHORIZATION");
    }

    /** A는 주어진 이슈 하나만 열린 채 OPEN_ISSUE로 빠지고 B만 확정됐다. */
    private void assertOnlyBClosed(String issueType, String stage) {
        assertThat(jdbcTemplate.queryForList("SELECT issue_type, stage FROM reconciliation_issue"
                + " WHERE status = 'OPEN'")).containsExactly(Map.of("issue_type", issueType, "stage", stage));
        SettlementRun run = onlyRun();
        assertThat(target(run.id(), "A").disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(target(run.id(), "A").exclusionReason()).isEqualTo(ExclusionReason.OPEN_ISSUE);
        assertThat(target(run.id(), "A").openIssueCount()).isEqualTo(1);
        assertThat(run.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(items.findByRunIdOrderById(run.id())).extracting(SettlementItem::provider).containsExactly("B");
    }

    @Test
    void finalWithoutRowsReopensVerificationAndExcludesGroup() {
        paidAndSubmitted();
        importAll("B");
        byte[] payouts = mockGateway.settlementFile("payouts", DAY);
        upload(SourceType.TRANSACTIONS, "A", mockGateway.settlementFile("transactions", DAY));
        upload(SourceType.PAYOUTS, "A", CsvTamper.of(payouts).replace(row -> true, set(NET_COLUMN, "70000")).build());
        byte[] file = mockGateway.settlementFile("acquisitions", DAY);
        upload(SourceType.ACQUISITIONS, "A",
                CsvTamper.of(file).header(set(HEADER_COMPLETENESS, "PARTIAL")).build());
        // 매입 영업일 D의 대기 기한(D+1)이 지난다
        testTime.advance(Duration.ofDays(1));
        reconcile();
        long unverified = jdbcTemplate.queryForObject("SELECT id FROM reconciliation_issue"
                + " WHERE issue_type = 'PAYOUT_UNVERIFIED' AND status = 'OPEN'", Long.class);
        closeService.close(unverified, "최종본을 기다리지 않는다", null, "op");
        testTime.advance(Duration.ofHours(1));
        upload(SourceType.ACQUISITIONS, "A", CsvTamper.of(file).removeRow(row -> true).build());
        reconcileJob.run(DAY.plusDays(1), "ops", "테스트");

        close();

        SettlementRun run = onlyRun();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM reconciliation_issue"
                + " WHERE issue_type = 'PAYOUT_GROSS_MISMATCH'", String.class)).isEqualTo("OPEN");
        assertThat(target(run.id(), "A").disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(target(run.id(), "A").exclusionReason()).isEqualTo(ExclusionReason.OPEN_ISSUE);
        assertThat(target(run.id(), "A").closedIssueCount()).isEqualTo(1);
        assertThat(items.findByRunIdOrderById(run.id())).extracting(SettlementItem::provider).containsExactly("B");
    }

    @Test
    void policyRegisteredDuringReconcileBlocksCloseUntilNextReconcile() throws Exception {
        settledDay();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        // 훅은 대사 스레드를 멈추기만 한다. 여기서 등록하면 이슈 쓰기 트랜잭션에 참여한다
        doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                held.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<JobRunSummary> running = executor.submit(
                    () -> reconcileJob.run(DAY.plusDays(1), "ops", "테스트"));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            registrar.register(new FeePolicyRegistrar.Registration("2", DAY,
                    Map.of("A", new BigDecimal("0.020000"), "B", new BigDecimal("0.015000")), "A 인상"), "ops");
            release.countDown();
            assertThat(running.get(10, TimeUnit.SECONDS).status()).isEqualTo(JobRunStatus.SUCCEEDED);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertThatThrownBy(this::close).isInstanceOfSatisfying(SettlementCloseNotReadyException.class,
                e -> assertThat(e.unmet()).containsExactly(Unmet.UNRECONCILED_POLICY));
        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
        assertThat(closeRunStatuses()).containsExactly("FAILED");

        reconcileJob.run(DAY.plusDays(1), "ops", "테스트");

        assertThat(count("SELECT COUNT(*) FROM settlement_policy_version WHERE reconciled_at IS NULL")).isZero();
        assertThat(jdbcTemplate.queryForList("SELECT source_ref, detail FROM reconciliation_issue"
                + " WHERE issue_type = 'FEE_MISMATCH' AND status = 'OPEN'"))
                .singleElement()
                .satisfies(issue -> {
                    assertThat(issue.get("source_ref")).isEqualTo(SourceRef.of("PAYOUT", "A", groupId("A")));
                    assertThat((String) issue.get("detail")).contains("2");
                });
        close();
        SettlementRun run = onlyRun();
        assertThat(target(run.id(), "A").exclusionReason()).isEqualTo(ExclusionReason.OPEN_ISSUE);
        assertThat(items.findByRunIdOrderById(run.id())).extracting(SettlementItem::provider).containsExactly("B");
    }

    @Test
    void closeIsNotReadyRightAfterRevalidation() {
        paidAndSubmitted();
        importAll("A");
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "B", DAY, RejectReason.MERCHANT_MISMATCH);
        byte[] payouts = mockGatewayB.settlementFile("payouts", DAY);
        assertThatThrownBy(() -> upload(SourceType.TRANSACTIONS, "B",
                mockGatewayB.settlementFile("transactions", DAY)))
                .isInstanceOf(SourceFileRejectedException.class);
        long rejectedId = count("SELECT MAX(id) FROM import_file");
        upload(SourceType.ACQUISITIONS, "B", mockGatewayB.settlementFile("acquisitions", DAY));
        upload(SourceType.PAYOUTS, "B", payouts);
        reconcile();
        SourceFileFixtures.acceptAgain(parser);

        importJob.revalidate(rejectedId, "ops", "설정을 고쳤다");

        assertThatThrownBy(this::close).isInstanceOfSatisfying(SettlementCloseNotReadyException.class,
                e -> assertThat(e.unmet()).containsExactlyInAnyOrder(Unmet.JOB_AFTER_RECONCILE,
                        Unmet.UNRECONCILED_FILE));
        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
    }

    @Test
    void closedGroupKeepsItsPolicyAfterRetroactiveRegistration() {
        settledDay();
        close();
        long runId = onlyRun().id();
        String stored = onlyRun().snapshotHash();
        assertThat(stored).isEqualTo(expectedHash());
        List<Map<String, Object>> before = storedRows(runId);

        feePolicies.register("2", DAY, Map.of("A", "0.020000", "B", "0.020000"));

        SnapshotReader.Snapshot snapshot = snapshotReader.read(runId);
        assertThat(SnapshotHash.of(snapshot.run(), snapshot.groups(), snapshot.adjustments())).isEqualTo(stored);
        reconcile();
        assertThat(storedRows(runId)).isEqualTo(before);
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'FEE_MISMATCH'")).isZero();
        assertThat(payoutGroupFacts.detail(new PayoutGroupKey("A", groupId("A")),
                LocalDate.ofInstant(testTime.now(), ZoneId.of("Asia/Seoul"))).orElseThrow().facts())
                .satisfies(facts -> {
                    assertThat(facts.policyVersion()).isEqualTo("1");
                    assertThat(facts.feeRate()).isEqualTo(new BigDecimal("0.015000"));
                });
        assertThat(count("SELECT COUNT(*) FROM settlement_policy_version WHERE reconciled_at IS NULL")).isZero();
    }

    @Test
    void nextRevisionOfSameDateUsesVersionApplicableThen() {
        paidAndSubmitted();
        importAll("A");
        reconcile();
        close();
        // B의 요율은 그대로여서 새 버전으로 평가해도 B에는 이슈가 없다
        feePolicies.register("2", DAY, Map.of("A", "0.020000", "B", "0.015000"));
        importAll("B");
        reconcile();

        close();

        assertThat(revision(1).policyVersion()).isEqualTo("1");
        assertThat(revision(2).policyVersion()).isEqualTo("2");
        assertThat(revision(2).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(item(revision(2).id(), "B").policyVersion()).isEqualTo("2");
        assertThat(item(revision(1).id(), "A").policyVersion()).isEqualTo("1");
    }

    /** 구분 문자·인코딩 문자가 든 ID와, 정확히 64자(코드 포인트)인 ID. */
    static List<String> oddGroupIds() {
        return List.of("G|1:%x \\y", ":%".repeat(32));
    }

    @ParameterizedTest
    @MethodSource("oddGroupIds")
    void oddIdentifiersCloseAndHashMatchesExpectedText(String groupId) {
        paidAndSubmitted();
        importFiles("A", UnaryOperator.identity(),
                file -> CsvTamper.of(file).replace(row -> true, set(PAYOUT_GROUP_ID_IN_PAYOUTS, groupId)).build(),
                file -> CsvTamper.of(file).replace(row -> true, set(PAYOUT_GROUP_ID_IN_ACQUISITIONS, groupId))
                        .build());
        reconcile();

        close();

        assertThat(groupId("A")).isEqualTo(groupId);
        SettlementRun run = onlyRun();
        assertThat(run.status()).isEqualTo(SettlementRunStatus.CLOSED);
        String sourceRef = SourceRef.of("PAYOUT", "A", groupId);
        assertThat(target(run.id(), "A").sourceRef()).isEqualTo(sourceRef);
        assertThat(item(run.id(), "A").sourceRef()).isEqualTo(sourceRef);
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1");
        addGroupA(expected, groupId);
        assertThat(run.snapshotHash()).isEqualTo(expected.hash());
        assertThat(expected.text()).contains("G|A|" + groupId.replace("\\", "\\\\").replace("|", "\\|") + "|");
    }

    // ---- 조정 ----

    /** 마감한 그룹 전체에 대한 조정을 기록한다. */
    private void adjust(String ref, String provider, long amount) {
        adjustmentService.record(new AdjustmentService.Command(ref, provider, groupId(provider), null, amount,
                "입금 차이 조정"), "op");
    }

    @Test
    void pendingAdjustmentEntersNextRunOfAnyDateOnce() {
        settledDay();
        close();
        adjust("ADJ-1", "A", -100);
        // 확정 뒤에 등록한 버전이 조정만 있는 회차에도 적힌다
        feePolicies.register("2", DAY, Map.of("A", "0.020000", "B", "0.015000"));
        reconcile();

        JobRunSummary summary = close();

        SettlementRun second = revision(2);
        assertThat(second.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(second.policyVersion()).isEqualTo("2");
        assertThat(items.findByRunIdOrderById(second.id()))
                .extracting(SettlementItem::kind, SettlementItem::sourceRef)
                .containsExactly(tuple(TargetKind.ADJUSTMENT, "ADJ:ADJ-1"));
        assertThat(summary.counts()).containsEntry("adjustments", 1L).containsEntry("included", 0L);

        assertThat(close().counts()).containsEntry("adjustments", 0L).doesNotContainKey("settlementRunId");
        assertThat(runs.count()).isEqualTo(2);

        // 대상 그룹의 매입 영업일이 아닌 날의 마감에도 들어간다
        adjust("ADJ-2", "B", 100);
        testTime.advance(Duration.ofDays(1));
        reconcileJob.run(DAY.plusDays(1), "ops", "테스트");
        job.run(DAY.plusDays(1), "closer", "일일 마감");

        SettlementRun nextDay = runs.findAll().stream()
                .filter(run -> run.businessDate().equals(DAY.plusDays(1)))
                .findFirst().orElseThrow();
        assertThat(nextDay.revision()).isEqualTo(1);
        assertThat(nextDay.policyVersion()).isEqualTo("2");
        assertThat(items.findByRunIdOrderById(nextDay.id())).extracting(SettlementItem::sourceRef)
                .containsExactly("ADJ:ADJ-2");
    }

    @Test
    void adjustmentRecordedAfterPrepareWaitsForNextRun() {
        // 1회차에는 A만 있다. B의 파일은 확정한 뒤에 받는다
        paidAndSubmitted();
        importAll("A");
        reconcile();
        close();
        importAll("B");
        reconcile();
        interruptAfterFirstChunk();
        assertThatThrownBy(this::close).hasMessage("중단");
        assertThat(revision(2).status()).isEqualTo(SettlementRunStatus.PREPARED);

        adjust("ADJ-1", "A", -100);
        close();

        assertThat(revision(2).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(items.findByRunIdOrderById(revision(2).id())).extracting(SettlementItem::kind)
                .containsExactly(TargetKind.GROUP);

        close();

        assertThat(revision(3).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(items.findByRunIdOrderById(revision(3).id())).extracting(SettlementItem::sourceRef)
                .containsExactly("ADJ:ADJ-1");
    }

    @Test
    void adjustmentDoesNotChangeTargetItemOrItsRunHash() {
        settledDay();
        close();
        long runId = onlyRun().id();
        List<Map<String, Object>> before = storedRows(runId);

        adjust("ADJ-1", "A", -100);

        assertThat(storedRows(runId)).isEqualTo(before);
        close();
        assertThat(storedRows(runId)).isEqualTo(before);
        assertThat(revision(1).snapshotHash()).isEqualTo(expectedHash());
        SnapshotReader.Snapshot snapshot = snapshotReader.read(runId);
        assertThat(SnapshotHash.of(snapshot.run(), snapshot.groups(), snapshot.adjustments()))
                .isEqualTo(expectedHash());
    }

    private void deposit(LocalDate date, String bankTransactionId, long amount) {
        importJob.upload(SourceType.DEPOSITS, "BANK-001", date, DepositFile.of("BANK-001", date)
                .row(bankTransactionId, "A:" + groupId("A"), amount).build(), "ops", "테스트");
    }

    private Map<String, Object> depositShort() {
        return jdbcTemplate.queryForMap("SELECT id, status, expected_amount, actual_amount FROM reconciliation_issue"
                + " WHERE issue_type = 'DEPOSIT_SHORT' AND source_ref = ?",
                SourceRef.of("PAYOUT", "A", groupId("A")));
    }

    @Test
    void depositShortIsClosedByAdjustmentAndStaysClosed() {
        settledDay();
        close();
        long runId = onlyRun().id();
        List<Map<String, Object>> before = storedRows(runId);
        // D+2에 100원 적게 들어오고 D+3에 대사한다
        testTime.advance(Duration.ofDays(1));
        deposit(DAY.plusDays(2), "BT-1", 206_750);
        testTime.advance(Duration.ofDays(1));
        reconcileJob.run(DAY.plusDays(3), "ops", "테스트");
        assertThat(depositShort()).containsEntry("status", IssueStatus.OPEN.name())
                .containsEntry("expected_amount", 206_850L).containsEntry("actual_amount", 206_750L);
        long issueId = (Long) depositShort().get("id");

        adjust("ADJ-1", "A", -100);
        closeService.close(issueId, "입금 차이를 조정", "ADJ-1", "op");
        reconcileJob.run(DAY.plusDays(3), "ops", "테스트");

        assertThat(depositShort()).containsEntry("status", IssueStatus.CLOSED.name());
        close();
        assertThat(items.findByRunIdOrderById(revision(2).id())).extracting(SettlementItem::sourceRef)
                .containsExactly("ADJ:ADJ-1");
        assertThat(storedRows(runId)).isEqualTo(before);

        // 50원이 더 들어오면 차이가 달라져 다시 열린다. 종결 기록은 남는다
        deposit(DAY.plusDays(3), "BT-2", 50);
        reconcileJob.run(DAY.plusDays(3), "ops", "테스트");

        assertThat(depositShort()).containsEntry("status", IssueStatus.OPEN.name())
                .containsEntry("expected_amount", 206_850L).containsEntry("actual_amount", 206_800L);
        assertThat(count("SELECT COUNT(*) FROM issue_closure WHERE issue_id = ?", issueId)).isEqualTo(1);
    }
}
