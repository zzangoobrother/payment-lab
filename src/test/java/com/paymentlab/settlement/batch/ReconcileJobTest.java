package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.ops.metrics.SettlementSnapshot;
import com.paymentlab.ops.metrics.SnapshotJdbc;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.InternalCheckReconciler;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.IssueRecorder;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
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
import com.paymentlab.settlement.infrastructure.ReconcileTargetReader;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 대사 작업(RECONCILE): 원천 도착, 내부 점검, reconciled_at 표시, 중단·경합을 검증한다. */
// 단위마다의 커밋과 훅 호출에 기대는 테스트가 있어 대사 묶음을 1로 둔다
@TestPropertySource(properties = "settlement.reconcile.chunk-size=1")
class ReconcileJobTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    ReconcileJob job;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    ReconcileTargetReader targetReader;
    @Autowired
    FeePolicyRegistrar registrar;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    IssueClosureRepository closures;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    InternalCheckReconciler internalCheck;
    @MockitoSpyBean
    IssueRecorder recorder;
    @Autowired
    DataSource dataSource;
    @Autowired
    BusinessCalendar calendar;
    @Autowired
    SettlementProperties properties;

    private JobRunSummary reconcile() {
        return job.run(DAY, "ops", "테스트");
    }

    private void importFiles(String... providers) {
        for (String provider : providers) {
            importJob.run(JobType.IMPORT_TRANSACTIONS, DAY, provider, "ops", "테스트");
            importJob.run(JobType.IMPORT_PAYOUTS, DAY, provider, "ops", "테스트");
            importJob.run(JobType.IMPORT_ACQUISITIONS, DAY, provider, "ops", "테스트");
        }
    }

    private List<ReconciliationIssue> issuesOf(IssueType type) {
        return issues.findAll().stream().filter(issue -> issue.issueType() == type).toList();
    }

    private static String fileRef(SourceType type, String provider) {
        return SourceRef.of("FILE", type.name(), provider, DAY);
    }

    /** id와 시각을 뺀 이슈의 내용. */
    private List<String> issueContents() {
        return issues.findAll().stream()
                .map(issue -> String.join("|", issue.stage().name(), issue.sourceRef(), issue.issueType().name(),
                        issue.status().name(), String.valueOf(issue.provider()), String.valueOf(issue.paymentId()),
                        issue.businessDate().toString(), String.valueOf(issue.detail())))
                .sorted()
                .toList();
    }

    private long unreconciledFiles() {
        return count("SELECT COUNT(*) FROM import_file WHERE reconciled_at IS NULL");
    }

    /** POINT Leg는 FAILED인데 예약이 HELD인 이상 예약을 만든다(Phase 3 P-6a). */
    private long orphanReservation() {
        testOrders.create("O-X", Channel.ONLINE, 100_000);
        testPoints.earn(1L, 30_000, testTime.now().plus(Duration.ofDays(30)));
        doAnswer(invocation -> {
            jdbcTemplate.update("DELETE FROM point_reservation_lot");
            return new GatewayResult.Declined("test");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-X", "O-X", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))), "mock-approve")).view().paymentId();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM point_reservation", String.class))
                .isEqualTo("HELD");
        return paymentId;
    }

    @Test
    void missingFilesAreWaitingThenOpenThenResolved() {
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary summary = reconcile();

        assertThat(summary.jobType()).isEqualTo(JobType.RECONCILE);
        assertThat(summary.scope()).isEqualTo("*");
        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).isEqualTo(Map.of("authKeys", 0L, "entries", 0L, "orphans", 0L,
                "payoutGroups", 0L, "deposits", 0L, "files", 0L));
        assertThat(issues.findAll())
                .extracting(ReconciliationIssue::sourceRef, ReconciliationIssue::stage,
                        ReconciliationIssue::issueType, ReconciliationIssue::status,
                        ReconciliationIssue::provider, ReconciliationIssue::businessDate)
                .containsExactlyInAnyOrder(
                        missing(SourceType.TRANSACTIONS, "A", IssueStage.AUTHORIZATION),
                        missing(SourceType.TRANSACTIONS, "B", IssueStage.AUTHORIZATION),
                        missing(SourceType.ACQUISITIONS, "A", IssueStage.ACQUISITION),
                        missing(SourceType.ACQUISITIONS, "B", IssueStage.ACQUISITION),
                        missing(SourceType.PAYOUTS, "A", IssueStage.DEPOSIT),
                        missing(SourceType.PAYOUTS, "B", IssueStage.DEPOSIT));

        // 기한은 D+1까지다
        testTime.advance(Duration.ofDays(1));
        reconcile();
        assertThat(issues.findAll()).extracting(ReconciliationIssue::status).containsOnly(IssueStatus.WAITING);
        testTime.advance(Duration.ofDays(1));
        reconcile();
        assertThat(issues.findAll()).extracting(ReconciliationIssue::status).containsOnly(IssueStatus.OPEN);

        importFiles("A", "B");
        reconcile();

        assertThat(issues.findAll()).hasSize(6).allSatisfy(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef()).startsWith("IMPORT_FILE:");
        });
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    private static org.assertj.core.groups.Tuple missing(SourceType type, String provider, IssueStage stage) {
        return org.assertj.core.api.Assertions.tuple(fileRef(type, provider), stage, IssueType.SOURCE_FILE_MISSING,
                IssueStatus.WAITING, provider, DAY);
    }

    @Test
    void emptyFilesCountAsArrivedAndOnlyMissingProviderIsReported() {
        testTime.advance(Duration.ofDays(1));
        importFiles("A");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary summary = reconcile();

        // D−1과 D의 거래 내역·지급 예정·매입 결과 파일
        assertThat(summary.counts()).containsEntry("files", 6L);
        assertThat(issues.findAll()).extracting(ReconciliationIssue::sourceRef).containsExactlyInAnyOrder(
                fileRef(SourceType.TRANSACTIONS, "B"), fileRef(SourceType.ACQUISITIONS, "B"),
                fileRef(SourceType.PAYOUTS, "B"));
        assertThat(unreconciledFiles()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void openFileIssueOfRemovedProviderIsStillEvaluated() {
        String ref = fileRef(SourceType.TRANSACTIONS, "Z");
        issues.save(ReconciliationIssue.raise(IssueStage.AUTHORIZATION, ref, IssueType.SOURCE_FILE_MISSING,
                new Verdict.Raise(IssueStatus.WAITING, null, null, null, "Z", null), DAY, testTime.now()));
        testTime.advance(Duration.ofDays(2));

        job.run(DAY.plusDays(2), "ops", "테스트");

        assertThat(issues.findByStageAndSourceRefAndIssueType(IssueStage.AUTHORIZATION, ref,
                IssueType.SOURCE_FILE_MISSING).orElseThrow().status()).isEqualTo(IssueStatus.OPEN);
    }

    @Test
    void orphanPointReservationIsReported() {
        long paymentId = orphanReservation();
        long reservationId = count("SELECT id FROM point_reservation");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile();

        assertThat(issuesOf(IssueType.ORPHAN_POINT_RESERVATION)).singleElement().satisfies(issue -> {
            assertThat(issue.stage()).isEqualTo(IssueStage.INTERNAL);
            assertThat(issue.sourceRef()).isEqualTo(SourceRef.of("RESERVATION", reservationId));
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.paymentId()).isEqualTo(paymentId);
            assertThat(issue.businessDate()).isEqualTo(DAY);
        });
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void orphanIssueResolvesWhenReservationIsNoLongerHeld() {
        orphanReservation();
        long reservationId = count("SELECT id FROM point_reservation");
        reconcile();
        jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED'");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile();

        assertThat(issuesOf(IssueType.ORPHAN_POINT_RESERVATION)).singleElement().satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef()).isEqualTo(SourceRef.of("RESERVATION", reservationId));
        });
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void requestsChangedSinceLastSuccessfulReconcileAreEvaluated() {
        paidPayment("O-1");
        long changed = paidPayment("O-2");
        long changedEntryId = count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id WHERE l.payment_id = ?""",
                changed);
        // 응답을 잃어 UNKNOWN으로 남는다. 매입 결과는 파일에 있다
        mockGateway.armAcquisitionFault("ACQ-" + changedEntryId, "DELAY_RESPONSE", 3_000);
        submitJob.run(DAY, "A", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        importFiles("A", "B");
        reconcile();
        // 매입 결과가 지급 그룹을 가리키므로 예정일 전의 입금 대기만 남는다
        assertThat(issues.findAll())
                .extracting(ReconciliationIssue::stage, ReconciliationIssue::issueType, ReconciliationIssue::status)
                .containsExactly(org.assertj.core.api.Assertions.tuple(IssueStage.DEPOSIT, IssueType.NOT_DEPOSITED,
                        IssueStatus.WAITING));

        testTime.advance(Duration.ofHours(1));
        // 재전송으로 청구 하나만 바뀐다. 평가됐는지 보려고 금액을 어긋나게 한다
        submitJob.run(DAY.plusDays(1), "A", "ops", "테스트");
        jdbcTemplate.update("UPDATE acquisition_request SET amount = 90000 WHERE payment_entry_id = ?",
                changedEntryId);
        // 다른 작업이 더 늦게 성공해도 기준은 마지막 대사의 시작 시각이다
        testTime.advance(Duration.ofHours(1));
        submitJob.run(DAY.plusDays(1), "A", "ops", "테스트");
        importFiles("A");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary summary = job.run(DAY.plusDays(1), "ops", "테스트");

        // 바뀌지 않은 O-1의 원장까지 보면 2가 되고, 바뀐 청구를 놓치면 0이 된다
        assertThat(summary.counts()).containsEntry("entries", 1L);
        assertThat(issuesOf(IssueType.ACQUISITION_AMOUNT_MISMATCH)).singleElement()
                .extracting(ReconciliationIssue::paymentId).isEqualTo(changed);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void rerunKeepsRowsAndFirstSeen() {
        orphanReservation();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        Instant first = testTime.now();
        reconcile();
        List<Long> ids = issues.findAll().stream().map(ReconciliationIssue::id).toList();
        testTime.advance(Duration.ofHours(1));

        reconcile();

        assertThat(issues.findAll()).hasSize(7).allSatisfy(issue -> {
            assertThat(issue.firstSeenAt()).isEqualTo(first);
            assertThat(issue.lastSeenAt()).isEqualTo(first.plus(Duration.ofHours(1)));
        }).extracting(ReconciliationIssue::id).containsExactlyElementsOf(ids);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void filesAreMarkedReconciledOnlyOnSuccess() {
        orphanReservation();
        testTime.advance(Duration.ofDays(1));
        importFiles("A");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        doThrow(new IllegalStateException("재조정 실패")).doCallRealMethod()
                .when(internalCheck).reconcile(any(), any());

        assertThatThrownBy(this::reconcile).hasMessage("재조정 실패");

        assertThat(unreconciledFiles()).isEqualTo(6);
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run WHERE job_type = 'RECONCILE'"
                + " AND status = 'FAILED'")).isEqualTo(1);
        assertThat(reconcile().counts()).containsEntry("files", 6L);
        assertThat(unreconciledFiles()).isZero();

        List<String> afterRetry = issueContents();
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        jdbcTemplate.update("UPDATE import_file SET reconciled_at = NULL");
        reconcile();

        assertThat(afterRetry).hasSize(4).isEqualTo(issueContents());
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void reconciledMarkAndSuccessAreAtomic() {
        testTime.advance(Duration.ofDays(1));
        importFiles("A");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        // 종료 트랜잭션의 실행 행 갱신만 실패시킨다. FAILED 기록은 제약을 통과한다
        jdbcTemplate.execute("ALTER TABLE settlement_job_run ADD CONSTRAINT chk_test_no_reconcile_success"
                + " CHECK (job_type <> 'RECONCILE' OR status <> 'SUCCEEDED')");
        try {
            assertThatThrownBy(this::reconcile).hasStackTraceContaining("chk_test_no_reconcile_success");
        } finally {
            jdbcTemplate.execute("ALTER TABLE settlement_job_run DROP CHECK chk_test_no_reconcile_success");
        }

        assertThat(unreconciledFiles()).isEqualTo(6);
        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM settlement_job_run WHERE job_type = 'RECONCILE'", String.class))
                .containsExactly("FAILED");
        assertThat(reconcile().counts()).containsEntry("files", 6L);
        assertThat(unreconciledFiles()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void sourceConflictStaysOpenAfterReconcile() {
        assertThat(mockGateway.authorizeStatus("R-1", 10_000, "mock-approve", testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofDays(1));
        byte[] file = mockGateway.settlementFile("transactions", DAY);
        byte[] changed = CsvTamper.of(file).replace(row -> true, row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(copy.indexOf("10000"), "12000");
            return copy;
        }).build();
        importJob.upload(SourceType.TRANSACTIONS, "A", DAY, file, "ops", "테스트");
        importJob.upload(SourceType.TRANSACTIONS, "A", DAY, changed, "ops", "테스트");
        ReconciliationIssue conflict = issuesOf(IssueType.SOURCE_CONFLICT).getFirst();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        testTime.advance(Duration.ofHours(1));

        reconcile();

        assertThat(issuesOf(IssueType.SOURCE_CONFLICT)).singleElement().satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.lastSeenAt()).isEqualTo(conflict.lastSeenAt());
        });
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void lateReturningReconcileWritesNothing() throws Exception {
        // 앞선 대사도 반영 대상 파일을 하나 갖게 한다
        importJob.upload(SourceType.TRANSACTIONS, "A", DAY.minusDays(1),
                mockGateway.settlementFile("transactions", DAY.minusDays(1)), "ops", "테스트");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                held.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<JobRunSummary> late = executor.submit(this::reconcile);
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            // lease가 지나고 영업일 D가 끝난다
            testTime.advance(Duration.ofDays(1));
            importFiles("A", "B");
            reconcile();
            Instant reconciledByNew = testTime.now();
            testTime.advance(Duration.ofMinutes(1));
            release.countDown();

            assertThatThrownBy(() -> late.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(RunLostException.class);

            assertThat(issues.count()).isZero();
            assertThat(unreconciledFiles()).isZero();
            assertThat(jdbcTemplate.queryForList("SELECT DISTINCT reconciled_at FROM import_file",
                    java.time.LocalDateTime.class))
                    .containsExactly(java.time.LocalDateTime.ofInstant(reconciledByNew, java.time.ZoneOffset.UTC));
            assertThat(jdbcTemplate.queryForList(
                    "SELECT status FROM settlement_job_run WHERE job_type = 'RECONCILE' ORDER BY id", String.class))
                    .containsExactly("ABANDONED", "SUCCEEDED");
            LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void missingPayoutFileIsReportedInDepositStage() {
        reconcile();
        assertThat(payoutFileIssue().status()).isEqualTo(IssueStatus.WAITING);
        testTime.advance(Duration.ofDays(2));
        reconcile();
        assertThat(payoutFileIssue().status()).isEqualTo(IssueStatus.OPEN);

        importJob.run(JobType.IMPORT_PAYOUTS, DAY, "A", "ops", "테스트");
        reconcile();

        assertThat(payoutFileIssue().status()).isEqualTo(IssueStatus.RESOLVED);
    }

    private ReconciliationIssue payoutFileIssue() {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.DEPOSIT, fileRef(SourceType.PAYOUTS, "A"),
                IssueType.SOURCE_FILE_MISSING).orElseThrow();
    }

    @Test
    void depositFilesAreNeverExpected() {
        importJob.upload(SourceType.DEPOSITS, "BANK-001", DAY,
                DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build(), "ops", "테스트");

        JobRunSummary summary = reconcile();

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).containsEntry("files", 1L);
        assertThat(unreconciledFiles()).isZero();
        assertThat(issues.findAll()).extracting(ReconciliationIssue::sourceRef)
                .noneMatch(ref -> ref.startsWith("FILE:DEPOSITS:"));
    }

    /**
     * A에 80,000원을 결제·청구하고 D+1에 최종본까지 적재한 뒤 순액 78,800원이 전액 입금된 그룹. 시드 요율로 대사해
     * 이 그룹에 미해결 이슈가 없다.
     *
     * @return 지급 그룹 ID
     */
    private String settledGroup() {
        paidPayment("O-1");
        submitJob.run(DAY, "A", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        importFiles("A", "B");
        String groupId = jdbcTemplate.queryForObject("SELECT payout_group_id FROM payout_record", String.class);
        LocalDate today = DAY.plusDays(1);
        importJob.upload(SourceType.DEPOSITS, "BANK-001", today,
                DepositFile.of("BANK-001", today).row("BT-1", "A:" + groupId, 78_800).build(), "ops", "테스트");
        // 청구의 마지막 변경이 이 대사의 시작보다 앞서야 다음 대사가 원장을 다시 모으지 않는다
        testTime.advance(Duration.ofHours(1));
        reconcile();
        assertThat(unresolvedOf(groupId)).isEmpty();
        testTime.advance(Duration.ofHours(1));
        return groupId;
    }

    private List<ReconciliationIssue> unresolvedOf(String groupId) {
        return issues.findAll().stream()
                .filter(issue -> issue.sourceRef().equals(SourceRef.of("PAYOUT", "A", groupId))
                        && issue.status().isUnresolved())
                .toList();
    }

    private LocalDateTime reconciledAtOf(String version) {
        return jdbcTemplate.queryForObject(
                "SELECT reconciled_at FROM settlement_policy_version WHERE version = ?", LocalDateTime.class, version);
    }

    private static void assertFeeMismatch(List<ReconciliationIssue> unresolved, long expected, String version) {
        assertThat(unresolved).singleElement().satisfies(issue -> {
            assertThat(issue.issueType()).isEqualTo(IssueType.FEE_MISMATCH);
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.expectedAmount()).isEqualTo(expected);
            assertThat(issue.actualAmount()).isEqualTo(1_200);
            assertThat(issue.detail()).isEqualTo("policyVersion=" + version + ";feeRate=0.020000");
        });
    }

    @Test
    void policyRegistrationReevaluatesUnclosedGroupsFromEffectiveDate() {
        String groupId = settledGroup();
        // 새 원천도 청구 변화도 없으면 그룹을 다시 보지 않는다
        assertThat(job.run(DAY.plusDays(1), "ops", "테스트").counts()).containsEntry("payoutGroups", 0L);
        feePolicies.register("2", DAY, Map.of("A", "0.020000", "B", "0.020000"));

        JobRunSummary summary = job.run(DAY.plusDays(1), "ops", "테스트");

        assertThat(summary.counts()).containsEntry("payoutGroups", 1L).containsEntry("files", 0L);
        // 순매입액 80,000원의 2%
        assertFeeMismatch(unresolvedOf(groupId), 1_600, "2");
        assertThat(reconciledAtOf("2")).isNotNull();
    }

    @Test
    void groupsBeforeEffectiveDateAreNotReevaluated() {
        String groupId = settledGroup();
        feePolicies.register("2", DAY.plusDays(1), Map.of("A", "0.020000", "B", "0.020000"));

        JobRunSummary summary = job.run(DAY.plusDays(1), "ops", "테스트");

        assertThat(summary.counts()).containsEntry("payoutGroups", 0L);
        assertThat(unresolvedOf(groupId)).isEmpty();
        assertThat(reconciledAtOf("2")).isNotNull();
    }

    @Test
    void onlyClosedRunItemsExcludeGroupFromReevaluation() {
        String groupId = settledGroup();
        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, item_count, prepared_by,"
                + " prepare_reason, prepared_at) VALUES (?, 1, 'PREPARED', 1, 'test', '테스트', UTC_TIMESTAMP(6))", DAY);
        jdbcTemplate.update("INSERT INTO settlement_item (run_id, kind, source_ref, provider, payout_group_id,"
                + " our_net, policy_version, created_at)"
                + " SELECT id, 'GROUP', ?, 'A', ?, 80000, '1', UTC_TIMESTAMP(6) FROM settlement_run",
                SourceRef.of("PAYOUT", "A", groupId), groupId);
        // 확정 전 회차의 항목은 아직 고정이 아니다. PREPARED 회차가 있으면 대사를 시작할 수 없으므로 평가 대상을 직접
        // 모은다. 마지막 대사를 지금보다 뒤로 두어 청구 변화로는 그룹이 들어오지 않게 하고 정책 묶음만 본다
        Instant lastStart = testTime.now().plusSeconds(1);
        PayoutGroupKey key = new PayoutGroupKey("A", groupId);
        assertThat(targetReader.collect(DAY.plusDays(1), lastStart, null).payoutGroups()).doesNotContain(key);
        assertThat(targetReader.collect(DAY.plusDays(1), lastStart, DAY).payoutGroups()).contains(key);

        jdbcTemplate.update("UPDATE settlement_run SET status = 'CLOSED', snapshot_hash = REPEAT('0', 64)");
        feePolicies.register("3", DAY, Map.of("A", "0.020000"));

        assertThat(job.run(DAY.plusDays(1), "ops", "테스트").counts()).containsEntry("payoutGroups", 0L);
    }

    @Test
    void registrationAfterTargetCollectionStaysUnreconciled() throws Exception {
        String groupId = settledGroup();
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
            Future<JobRunSummary> running = executor.submit(() -> job.run(DAY.plusDays(1), "ops", "테스트"));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            Map<String, BigDecimal> rates = Map.of("A", new BigDecimal("0.02"), "B", new BigDecimal("0.02"));
            assertThat(registrar.register(new FeePolicyRegistrar.Registration("2", DAY, rates, "인상"), "ops")
                    .created()).isTrue();
            assertThat(count("SELECT COUNT(*) FROM settlement_policy_version WHERE version = '2'")).isEqualTo(1);
            release.countDown();

            JobRunSummary summary = running.get(10, TimeUnit.SECONDS);

            assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
            assertThat(summary.counts()).containsEntry("payoutGroups", 0L);
            assertThat(reconciledAtOf("2")).isNull();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertThat(job.run(DAY.plusDays(1), "ops", "테스트").counts()).containsEntry("payoutGroups", 1L);
        assertFeeMismatch(unresolvedOf(groupId), 1_600, "2");
        assertThat(reconciledAtOf("2")).isNotNull();
    }

    @Test
    void failedReconcileDoesNotMarkVersions() {
        feePolicies.register("2", DAY, Map.of("A", "0.020000"));
        doThrow(new IllegalStateException("재조정 실패")).doCallRealMethod()
                .when(internalCheck).reconcile(any(), any());

        assertThatThrownBy(this::reconcile).hasMessage("재조정 실패");

        assertThat(reconciledAtOf("2")).isNull();
        reconcile();
        assertThat(reconciledAtOf("2")).isNotNull();
    }

    @Test
    void partiallyCommittedReconcileShowsFailed() {
        paidPayment("O-1");
        paidPayment("O-2");
        reconcile();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SettlementSnapshot snapshot = new SettlementSnapshot(new SnapshotJdbc(dataSource), registry, calendar,
                properties);
        snapshot.refresh(testTime.now());
        assertThat(notAcquired(registry, "WAITING")).isEqualTo(2);
        assertThat(MeterProbe.gauge(registry, "settlement.reconcile.latest", "status", "SUCCEEDED")).hasValue(1);

        // 매입 기한(D+1)을 넘기면 두 원장의 NOT_ACQUIRED가 OPEN이 될 차례다. 둘째 매입 판정만 실패시킨다
        testTime.advance(Duration.ofDays(2));
        AtomicInteger acquisitionCalls = new AtomicInteger();
        doAnswer(invocation -> {
            if (acquisitionCalls.incrementAndGet() == 2) {
                throw new IllegalStateException("매입 판정 실패");
            }
            return invocation.callRealMethod();
        }).when(recorder).applyAll(eq(IssueStage.ACQUISITION), any(), any(), any());
        assertThatThrownBy(this::reconcile).hasMessage("매입 판정 실패");

        assertThat(issuesOf(IssueType.NOT_ACQUIRED)).extracting(ReconciliationIssue::status)
                .containsExactlyInAnyOrder(IssueStatus.OPEN, IssueStatus.WAITING);
        snapshot.refresh(testTime.now());
        assertThat(notAcquired(registry, "OPEN")).isEqualTo(1);
        assertThat(notAcquired(registry, "WAITING")).isEqualTo(1);
        assertThat(MeterProbe.gauge(registry, "settlement.reconcile.latest", "status", "FAILED")).hasValue(1);
        assertThat(MeterProbe.gauge(registry, "settlement.reconcile.latest", "status", "SUCCEEDED")).hasValue(0);
    }

    private static double notAcquired(SimpleMeterRegistry registry, String status) {
        return registry.find("settlement.issues").tags("issue_type", "NOT_ACQUIRED", "status", status).gauges()
                .stream().mapToDouble(Gauge::value).sum();
    }

    @Test
    void closedFileMissingAndOrphanReservationStayClosedAfterReconcile() {
        orphanReservation();
        testTime.advance(Duration.ofDays(2));
        reconcile();
        ReconciliationIssue arriving = fileIssue(IssueStage.AUTHORIZATION, SourceType.TRANSACTIONS, "A");
        ReconciliationIssue neverArriving = fileIssue(IssueStage.AUTHORIZATION, SourceType.TRANSACTIONS, "B");
        ReconciliationIssue orphan = issuesOf(IssueType.ORPHAN_POINT_RESERVATION).getFirst();
        List<Long> ids = List.of(arriving.id(), neverArriving.id(), orphan.id());
        ids.forEach(id -> closeService.close(id, "확인함", null, "op"));
        List<String> closureRefs = closures.findByIssueIdInOrderById(ids).stream()
                .map(closure -> SourceRef.of("CLOSURE", closure.id()))
                .toList();
        assertThat(closureRefs).hasSize(3);
        testTime.advance(Duration.ofHours(1));
        importFiles("A");
        Instant evaluated = testTime.now();

        reconcile();

        assertStillClosed(ids, closureRefs);
        // 파일이 아직 없는 B와 그대로인 예약은 다시 발견돼 lastSeenAt만 바뀐다. 파일이 온 A는 해소 판정이라 그대로다
        assertThat(issues.findById(neverArriving.id()).orElseThrow().lastSeenAt()).isEqualTo(evaluated);
        assertThat(issues.findById(orphan.id()).orElseThrow().lastSeenAt()).isEqualTo(evaluated);
        assertThat(issues.findById(arriving.id()).orElseThrow().lastSeenAt()).isEqualTo(arriving.lastSeenAt());

        // 예약이 더는 이상 예약이 아니어도 사람이 닫은 기록은 그대로다
        jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED'");
        reconcile();

        assertStillClosed(ids, closureRefs);
        assertThat(closures.findByIssueIdInOrderById(ids)).hasSize(3);
    }

    private void assertStillClosed(List<Long> ids, List<String> closureRefs) {
        for (int i = 0; i < ids.size(); i++) {
            ReconciliationIssue issue = issues.findById(ids.get(i)).orElseThrow();
            assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
            assertThat(issue.resolutionRef()).isEqualTo(closureRefs.get(i));
        }
    }

    private ReconciliationIssue fileIssue(IssueStage stage, SourceType type, String provider) {
        return issues.findByStageAndSourceRefAndIssueType(stage, fileRef(type, provider),
                IssueType.SOURCE_FILE_MISSING).orElseThrow();
    }
}
