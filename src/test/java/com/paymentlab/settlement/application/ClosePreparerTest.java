package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.settlement.application.ClosePreparer.Prepared;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.ExclusionReason;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.domain.TargetKind;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.MockGatewayClient;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 마감의 준비 단계(4c 설계 5.3)를 실제 결제·청구 전송·Mock 파일·대사 뒤에 검증한다. */
class ClosePreparerTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** 지급 예정 파일의 컬럼 위치. */
    private static final int NET_COLUMN = 3;

    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ClosePreparer preparer;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementRunRepository runs;
    @Autowired
    SettlementRunTargetRepository targets;
    @Autowired
    JsonMapper jsonMapper;
    @MockitoSpyBean
    SettlementHooks hooks;

    private MockGatewayClient mock(String provider) {
        return "A".equals(provider) ? mockGateway : mockGatewayB;
    }

    /** 결제사마다 결제 하나를 만들고 D에 청구한 뒤 D+1로 옮긴다. */
    private void paidAndSubmitted(String... providers) {
        for (String provider : providers) {
            if ("B".equals(provider)) {
                routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
            }
            paidPayment("O-" + provider);
        }
        for (String provider : providers) {
            submitJob.run(DAY, provider, "ops", "테스트");
        }
        testTime.advance(Duration.ofDays(1));
    }

    private void upload(SourceType type, String provider, byte[] content) {
        importJob.upload(type, provider, DAY, content, "ops", "테스트");
    }

    private void uploadTransactions(String provider) {
        upload(SourceType.TRANSACTIONS, provider, mock(provider).settlementFile("transactions", DAY));
    }

    private void uploadAcquisitions(String provider) {
        upload(SourceType.ACQUISITIONS, provider, mock(provider).settlementFile("acquisitions", DAY));
    }

    /** 지급 예정 파일을 먼저 받아야 그 뒤의 매입 결과 파일이 FINAL이다. */
    private void importAll(String provider) {
        byte[] payouts = mock(provider).settlementFile("payouts", DAY);
        uploadTransactions(provider);
        uploadAcquisitions(provider);
        upload(SourceType.PAYOUTS, provider, payouts);
    }

    /** 지급 대상액이 100원 큰 지급 예정을 적재한다. */
    private void importWithGrossMismatch(String provider) {
        byte[] payouts = mock(provider).settlementFile("payouts", DAY);
        uploadTransactions(provider);
        uploadAcquisitions(provider);
        upload(SourceType.PAYOUTS, provider, CsvTamper.of(payouts).replace(row -> true, row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(NET_COLUMN, Long.toString(Long.parseLong(row.get(NET_COLUMN)) + 100));
            return copy;
        }).build());
    }

    private void reconcile(LocalDate businessDate) {
        reconcileJob.run(businessDate, "ops", "테스트");
    }

    private JobRequest closeRequest() {
        return new JobRequest(JobType.CLOSE_SETTLEMENT, DAY, "*", "closer", "일일 마감");
    }

    private Prepared prepare() {
        AtomicReference<Prepared> prepared = new AtomicReference<>();
        runner.run(closeRequest(), run -> prepared.set(preparer.prepare(run, DAY)));
        return prepared.get();
    }

    private void assertNotReady(Unmet... expected) {
        assertThatThrownBy(this::prepare).isInstanceOfSatisfying(SettlementCloseNotReadyException.class,
                e -> assertThat(e.unmet()).containsExactlyInAnyOrder(expected));
        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
        assertThat(count("SELECT COUNT(*) FROM settlement_run_target")).isZero();
    }

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT payout_group_id FROM acquisition_record WHERE provider = ?",
                String.class, provider);
    }

    private SettlementRunTarget target(long runId, String provider) {
        return targets.findByRunIdOrderById(runId).stream()
                .filter(target -> provider.equals(target.provider()))
                .findFirst().orElseThrow();
    }

    /** 마감 실행의 요약. */
    private Map<String, Long> closeSummary() {
        String summary = jdbcTemplate.queryForObject("SELECT summary FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT' ORDER BY id DESC LIMIT 1", String.class);
        return jsonMapper.readValue(summary, new TypeReference<Map<String, Long>>() { });
    }

    @Test
    void preparesRunWithIncludedAndExcludedTargets() {
        paidAndSubmitted("A", "B");
        importAll("A");
        importWithGrossMismatch("B");
        reconcile(DAY);
        AtomicReference<Prepared> prepared = new AtomicReference<>();

        assertThatThrownBy(() -> runner.run(closeRequest(), run -> {
            prepared.set(preparer.prepare(run, DAY));
            throw new IllegalStateException("준비 뒤 중단");
        })).hasMessage("준비 뒤 중단");

        long runId = prepared.get().settlementRunId();
        SettlementRun run = runs.findPrepared().orElseThrow();
        assertThat(run.id()).isEqualTo(runId);
        assertThat(run.businessDate()).isEqualTo(DAY);
        assertThat(run.status()).isEqualTo(SettlementRunStatus.PREPARED);
        assertThat(run.revision()).isEqualTo(1);
        assertThat(run.policyVersion()).isEqualTo("1");
        assertThat(run.preparedBy()).isEqualTo("closer");
        assertThat(run.prepareReason()).isEqualTo("일일 마감");
        assertThat(run.preparedAt()).isEqualTo(testTime.now());
        assertThat(run.itemCount()).isZero();
        assertThat(targets.findByRunIdOrderById(runId))
                .extracting(SettlementRunTarget::kind, SettlementRunTarget::provider,
                        SettlementRunTarget::payoutGroupId, SettlementRunTarget::disposition,
                        SettlementRunTarget::exclusionReason, SettlementRunTarget::openIssueCount,
                        SettlementRunTarget::closedIssueCount, SettlementRunTarget::processed)
                .containsExactly(
                        tuple(TargetKind.GROUP, "A", groupId("A"), TargetDisposition.INCLUDED, null, 0, 0, false),
                        tuple(TargetKind.GROUP, "B", groupId("B"), TargetDisposition.EXCLUDED,
                                ExclusionReason.OPEN_ISSUE, 1, 0, false));
        assertThat(target(runId, "A").sourceRef()).isEqualTo("PAYOUT:A:" + groupId("A"));
        assertThat(targets.countByRunIdAndDispositionAndProcessed(runId, TargetDisposition.INCLUDED, false))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT'", String.class)).isEqualTo("FAILED");
        assertThat(closeSummary()).containsOnly(Map.entry("settlementRunId", runId), Map.entry("revision", 1L),
                Map.entry("candidates", 2L), Map.entry("included", 1L), Map.entry("excluded", 1L),
                Map.entry("adjustments", 0L));
    }

    @Test
    void nothingToCloseCreatesNoRun() {
        paidAndSubmitted("A");
        importWithGrossMismatch("A");
        reconcile(DAY);

        Prepared prepared = prepare();

        assertThat(prepared.settlementRunId()).isNull();
        assertThat(prepared.evaluation().nothingToClose()).isTrue();
        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
        assertThat(count("SELECT COUNT(*) FROM settlement_run_target")).isZero();
        assertThat(closeSummary()).containsOnly(Map.entry("candidates", 1L), Map.entry("included", 0L),
                Map.entry("excluded", 1L), Map.entry("adjustments", 0L));
    }

    @Test
    void groupWithoutPayoutIsRecordedAsNoPayout() {
        paidAndSubmitted("A", "B");
        importAll("A");
        uploadTransactions("B");
        uploadAcquisitions("B");
        reconcile(DAY);

        long runId = prepare().settlementRunId();

        assertThat(target(runId, "B").disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(target(runId, "B").exclusionReason()).isEqualTo(ExclusionReason.NO_PAYOUT);
        assertThat(target(runId, "B").payoutGroupId()).isEqualTo(groupId("B"));
        assertThat(target(runId, "A").disposition()).isEqualTo(TargetDisposition.INCLUDED);
    }

    @Test
    void notDepositedGroupIsIncluded() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'NOT_DEPOSITED'"
                + " AND status = 'WAITING'")).isEqualTo(1);

        long runId = prepare().settlementRunId();

        assertThat(target(runId, "A").disposition()).isEqualTo(TargetDisposition.INCLUDED);
        assertThat(target(runId, "A").openIssueCount()).isZero();
    }

    @Test
    void pendingAdjustmentsAreTargetsAndItemizedGroupsAreNotCandidates() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);
        // A 그룹이 이미 항목에 있는 앞 회차와, 대기 조정 둘·항목에 들어간 조정 하나
        jdbcTemplate.update("""
                INSERT INTO settlement_run (id, business_date, revision, status, snapshot_hash, item_count,
                    prepared_by, prepare_reason, prepared_at)
                VALUES (1000, ?, 1, 'CLOSED', 'h', 2, 'ops', 'r', NOW(6))""", DAY);
        jdbcTemplate.update("""
                INSERT INTO settlement_item (id, run_id, kind, source_ref, provider, payout_group_id, our_net,
                    policy_version, created_at)
                VALUES (1000, 1000, 'GROUP', ?, 'A', ?, 1, '1', NOW(6))""", "PAYOUT:A:" + groupId("A"),
                groupId("A"));
        for (String ref : List.of("adj-b", "ADJ-A", "adj-done")) {
            jdbcTemplate.update("""
                    INSERT INTO settlement_adjustment (adjustment_ref, target_item_id, amount, reason, created_by,
                        created_at)
                    VALUES (?, 1000, -100, 'r', 'ops', NOW(6))""", ref);
        }
        jdbcTemplate.update("""
                INSERT INTO settlement_item (run_id, kind, source_ref, provider, payout_group_id, adjustment_id,
                    amount, created_at)
                SELECT 1000, 'ADJUSTMENT', 'ADJ:adj-done', 'A', ?, id, amount, NOW(6)
                FROM settlement_adjustment WHERE adjustment_ref = 'adj-done'""", groupId("A"));

        Prepared prepared = prepare();

        assertThat(prepared.evaluation().candidates()).isEmpty();
        assertThat(runs.findPrepared().orElseThrow().revision()).isEqualTo(2);
        assertThat(targets.findByRunIdOrderById(prepared.settlementRunId()))
                .extracting(SettlementRunTarget::kind, SettlementRunTarget::sourceRef,
                        SettlementRunTarget::disposition)
                .containsExactly(tuple(TargetKind.ADJUSTMENT, "ADJ:ADJ-A", TargetDisposition.INCLUDED),
                        tuple(TargetKind.ADJUSTMENT, "ADJ:adj-b", TargetDisposition.INCLUDED));
        assertThat(targets.findByRunIdOrderById(prepared.settlementRunId()))
                .allSatisfy(target -> assertThat(target.adjustmentId()).isNotNull());
        assertThat(closeSummary()).containsEntry("adjustments", 2L).containsEntry("candidates", 0L);
    }

    @Test
    void notReadyWithoutSucceededReconcileOfThatDate() {
        paidAndSubmitted("A");
        importAll("A");
        assertNotReady(Unmet.NO_RECONCILE_OF_DATE, Unmet.UNRECONCILED_FILE);

        // 다른 영업일의 성공한 대사와 그 영업일의 실패한 대사는 조건을 채우지 않는다
        reconcile(DAY.plusDays(1));
        assertThatThrownBy(() -> runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), run -> {
            throw new IllegalStateException("대사 실패");
        })).hasMessage("대사 실패");
        assertNotReady(Unmet.NO_RECONCILE_OF_DATE);
    }

    @Test
    void notReadyWhenSubmitOrImportStartedAfterLastReconcile() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);

        assertThatThrownBy(() -> runner.run(new JobRequest(JobType.IMPORT_DEPOSITS, DAY, "BANK-001", "ops", "테스트"),
                run -> {
                    throw new IllegalStateException("적재 실패");
                })).hasMessage("적재 실패");
        assertNotReady(Unmet.JOB_AFTER_RECONCILE);

        reconcile(DAY);
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트"), run -> { });
        assertNotReady(Unmet.JOB_AFTER_RECONCILE);
    }

    @Test
    void notReadyWithUnreconciledFileOrPolicy() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);

        jdbcTemplate.update("UPDATE import_file SET reconciled_at = NULL WHERE source_type = 'PAYOUTS'");
        assertNotReady(Unmet.UNRECONCILED_FILE);

        reconcile(DAY);
        feePolicies.register("2", DAY, Map.of("A", "0.015000", "B", "0.015000"));
        assertNotReady(Unmet.UNRECONCILED_POLICY);
    }

    @Test
    void jobsOfSameInstantAreOrderedByRunId() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);
        runner.run(new JobRequest(JobType.IMPORT_TRANSACTIONS, DAY, "A", "ops", "테스트"), run -> { });
        assertNotReady(Unmet.JOB_AFTER_RECONCILE);

        reconcile(DAY);
        assertThat(prepare().settlementRunId()).isNotNull();
        // 대사·적재·마감의 시작 시각이 모두 같아 시각으로는 선후를 가릴 수 없었다
        assertThat(count("SELECT COUNT(DISTINCT started_at) FROM settlement_job_run WHERE business_date = ?"
                + " AND job_type <> 'SUBMIT_ACQUISITION'", DAY)).isEqualTo(1);
    }

    @Test
    void groupWhoseStoredIssuesMissNewVerdictIsVerdictChanged() {
        paidAndSubmitted("A", "B");
        importAll("A");
        importAll("B");
        reconcile(DAY);
        // 대사를 건너뛴 상태: 요율이 바뀐 버전을 대사한 것으로만 표시한다
        feePolicies.register("2", DAY, Map.of("A", "0.020000", "B", "0.015000"));
        feePolicies.markAllReconciled();

        long runId = prepare().settlementRunId();

        assertThat(runs.findPrepared().orElseThrow().policyVersion()).isEqualTo("2");
        assertThat(target(runId, "A").disposition()).isEqualTo(TargetDisposition.EXCLUDED);
        assertThat(target(runId, "A").exclusionReason()).isEqualTo(ExclusionReason.VERDICT_CHANGED);
        assertThat(target(runId, "A").openIssueCount()).isZero();
        assertThat(target(runId, "B").disposition()).isEqualTo(TargetDisposition.INCLUDED);
    }

    @Test
    void failureBeforePrepareCommitLeavesNothing() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile(DAY);
        doThrow(new IllegalStateException("커밋 전 실패")).when(hooks).beforeClosePrepareCommit(DAY);

        assertThatThrownBy(this::prepare).hasMessage("커밋 전 실패");

        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
        assertThat(count("SELECT COUNT(*) FROM settlement_run_target")).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT summary FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT'", String.class)).isNull();
    }
}
