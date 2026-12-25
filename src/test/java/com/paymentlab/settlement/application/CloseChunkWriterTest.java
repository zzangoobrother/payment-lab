package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.TargetKind;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.MockGatewayClient;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 마감의 청크(4c 설계 5.3·5.4)를 실제 결제·청구 전송·Mock 파일·대사·준비 뒤에 검증한다. */
@TestPropertySource(properties = "settlement.close.chunk-size=1")
class CloseChunkWriterTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** 80,000원 그룹의 수수료와 순액. */
    private static final long FEE = 1_200;
    private static final long NET = AMOUNT - FEE;
    /** 매입 결과 파일의 컬럼 위치. */
    private static final int EXTERNAL_ID_COLUMN = 0;
    private static final int REQUEST_ID_COLUMN = 1;
    private static final int ORIGINAL_COLUMN = 3;
    /** 지급 예정 파일의 컬럼 위치. */
    private static final int NET_COLUMN = 3;
    private static final int STATUS_COLUMN = 6;

    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ClosePreparer preparer;
    @Autowired
    CloseChunkWriter writer;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    CancelService cancelService;
    @Autowired
    SettlementRunRepository runs;
    @Autowired
    SettlementRunTargetRepository targets;
    @Autowired
    SettlementItemRepository items;
    @Autowired
    SettlementItemLineRepository lines;
    @Autowired
    SettlementAdjustmentRepository adjustments;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;

    private MockGatewayClient mock(String provider) {
        return "A".equals(provider) ? mockGateway : mockGatewayB;
    }

    private void submitAndNextDay(String... providers) {
        for (String provider : providers) {
            submitJob.run(DAY, provider, "ops", "테스트");
        }
        testTime.advance(Duration.ofDays(1));
    }

    /** 결제사마다 결제 하나를 만들고 D에 청구한 뒤 D+1로 옮긴다. */
    private void paidAndSubmitted(String... providers) {
        for (String provider : providers) {
            if ("B".equals(provider)) {
                routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
            }
            paidPayment("O-" + provider);
        }
        submitAndNextDay(providers);
    }

    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        return paymentService.pay(command("PAY-" + orderRef, orderRef, amount, "mock-approve")).view().paymentId();
    }

    private void upload(SourceType type, String provider, byte[] content) {
        importJob.upload(type, provider, DAY, content, "ops", "테스트");
    }

    /** 지급 예정 파일을 먼저 받아야 그 뒤의 매입 결과 파일이 FINAL이다. */
    private void importFiles(String provider, UnaryOperator<byte[]> payoutChange,
            UnaryOperator<byte[]> acquisitionChange) {
        byte[] payouts = mock(provider).settlementFile("payouts", DAY);
        upload(SourceType.TRANSACTIONS, provider, mock(provider).settlementFile("transactions", DAY));
        upload(SourceType.ACQUISITIONS, provider,
                acquisitionChange.apply(mock(provider).settlementFile("acquisitions", DAY)));
        upload(SourceType.PAYOUTS, provider, payoutChange.apply(payouts));
    }

    private void importAll(String provider) {
        importFiles(provider, UnaryOperator.identity(), UnaryOperator.identity());
    }

    private void reconcile() {
        reconcileJob.run(DAY, "ops", "테스트");
    }

    /** 열린 이슈를 모두 수동 종결하고 종결한 수를 돌려준다. */
    private int closeOpenIssues() {
        List<Long> open = jdbcTemplate.queryForList("SELECT id FROM reconciliation_issue WHERE status = 'OPEN'",
                Long.class);
        open.forEach(id -> closeService.close(id, "결제사 확인", null, "op"));
        return open.size();
    }

    private JobRequest closeRequest() {
        return new JobRequest(JobType.CLOSE_SETTLEMENT, DAY, "*", "closer", "일일 마감");
    }

    private long prepare() {
        AtomicLong runId = new AtomicLong();
        runner.run(closeRequest(), run -> runId.set(preparer.prepare(run, DAY).settlementRunId()));
        return runId.get();
    }

    private int writeNext(long runId, int chunkIndex) {
        AtomicReference<Integer> written = new AtomicReference<>();
        runner.run(closeRequest(), run -> written.set(writer.writeNext(run, runId, chunkIndex)));
        return written.get();
    }

    private void writeAll(long runId) {
        int chunkIndex = 0;
        while (writeNext(runId, chunkIndex) > 0) {
            chunkIndex++;
        }
    }

    /** 확정(Task 6) 대신 회차를 직접 CLOSED로 바꾼다. */
    private void closeRun(long runId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> runs.findForUpdateById(runId)
                .orElseThrow()
                .close("0".repeat(64), items.findByRunIdOrderById(runId).size(), testTime.now()));
    }

    private SettlementItem onlyItem(long runId) {
        List<SettlementItem> written = items.findByRunIdOrderById(runId);
        assertThat(written).hasSize(1);
        return written.getFirst();
    }

    private List<SettlementItemLine> linesOf(SettlementItem item) {
        return lines.findByItemIdInOrderById(List.of(item.id()));
    }

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record"
                + " WHERE provider = ?", String.class, provider);
    }

    private static UnaryOperator<List<String>> set(int column, String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(column, value);
            return copy;
        };
    }

    @Test
    void writesGroupItemWithPdfExampleValuesAndLines() {
        long first = pay("O-1", 100_000);
        long second = pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + canceled, canceled));
        submitAndNextDay("A");
        importAll("A");
        reconcile();
        long runId = prepare();

        assertThat(writeNext(runId, 0)).isEqualTo(1);

        SettlementItem item = onlyItem(runId);
        assertThat(item.kind()).isEqualTo(TargetKind.GROUP);
        assertThat(item.sourceRef()).isEqualTo("PAYOUT:A:" + groupId("A"));
        assertThat(item.provider()).isEqualTo("A");
        assertThat(item.payoutGroupId()).isEqualTo(groupId("A"));
        assertThat(item.expectedDate()).isEqualTo(DAY.plusDays(2));
        assertThat(item.payoutStatus()).isEqualTo("SCHEDULED");
        assertThat(item.purchaseSum()).isEqualTo(210_000L);
        assertThat(item.refundSum()).isZero();
        assertThat(item.ourNet()).isEqualTo(210_000L);
        assertThat(item.policyVersion()).isEqualTo("1");
        assertThat(item.feeRate()).isEqualTo(new BigDecimal("0.015000"));
        assertThat(item.ourFee()).isEqualTo(3_150L);
        assertThat(item.payoutNet()).isEqualTo(206_850L);
        assertThat(item.payoutFee()).isEqualTo(3_150L);
        assertThat(item.payoutGross()).isEqualTo(210_000L);
        assertThat(item.expectedDeposit()).isEqualTo(206_850L);
        assertThat(item.closedIssueCount()).isZero();
        assertThat(item.createdAt()).isEqualTo(testTime.now());
        assertThat(item.adjustmentId()).isNull();
        assertThat(item.amount()).isNull();
        assertThat(linesOf(item))
                .extracting(SettlementItemLine::kind, SettlementItemLine::resultAmount,
                        SettlementItemLine::requestAmount, SettlementItemLine::paymentId,
                        SettlementItemLine::counted, SettlementItemLine::exclusion)
                .containsExactlyInAnyOrder(tuple("PURCHASE", 100_000L, 100_000L, first, true, null),
                        tuple("PURCHASE", 110_000L, 110_000L, second, true, null));
        assertThat(linesOf(item)).allSatisfy(line -> {
            assertThat(line.paymentEntryId()).isNotNull();
            assertThat(line.requestId()).isEqualTo("ACQ-" + line.paymentEntryId());
            assertThat(line.externalAcquisitionId()).isNotBlank();
            assertThat(line.acquisitionRecordId()).isPositive();
        });
        assertThat(targets.findByRunIdOrderById(runId)).allMatch(SettlementRunTarget::processed);
    }

    @Test
    void oneChunkProcessesChunkSizeTargetsInByteOrder() {
        paidAndSubmitted("A", "B");
        importAll("A");
        importAll("B");
        reconcile();
        long runId = prepare();
        // 대상 행의 ID 순서를 뒤집어 처리 순서가 source_ref 순인지 본다
        jdbcTemplate.update("UPDATE settlement_run_target SET id = id + 1000 WHERE provider = 'A'");

        assertThat(writeNext(runId, 0)).isEqualTo(1);
        assertThat(items.findByRunIdOrderById(runId)).extracting(SettlementItem::provider).containsExactly("A");
        assertThat(writeNext(runId, 1)).isEqualTo(1);
        assertThat(writeNext(runId, 2)).isZero();

        assertThat(items.findByRunIdOrderById(runId)).extracting(SettlementItem::provider)
                .containsExactly("A", "B");
    }

    @Test
    void uncountedResultIsStillALineWithItsExclusion() {
        paidAndSubmitted("A");
        importFiles("A", UnaryOperator.identity(), file -> {
            List<String> original = List.of(new String(file).lines().skip(2).findFirst().orElseThrow().split(",", -1));
            return CsvTamper.of(file)
                    .addRow(set(EXTERNAL_ID_COLUMN, "A-ACQ-DIRECT")
                            .andThen(set(REQUEST_ID_COLUMN, "DIRECT-1"))
                            .andThen(set(ORIGINAL_COLUMN, "EXT-NONE"))
                            .apply(original))
                    .build();
        });
        reconcile();
        int closed = closeOpenIssues();
        assertThat(closed).isPositive();
        long runId = prepare();

        writeNext(runId, 0);

        SettlementItem item = onlyItem(runId);
        assertThat(item.ourNet()).isEqualTo(AMOUNT);
        assertThat(item.closedIssueCount()).isEqualTo(closed);
        SettlementItemLine line = lines.findByItemIdAndExternalAcquisitionId(item.id(), "A-ACQ-DIRECT")
                .orElseThrow();
        assertThat(line.counted()).isFalse();
        assertThat(line.exclusion()).isEqualTo("NO_REQUEST");
        assertThat(line.requestId()).isEqualTo("DIRECT-1");
        assertThat(line.resultAmount()).isEqualTo(AMOUNT);
        assertThat(line.requestAmount()).isNull();
        assertThat(line.paymentEntryId()).isNull();
        assertThat(line.paymentId()).isNull();
        assertThat(linesOf(item)).hasSize(2);
    }

    @Test
    void mismatchedGroupKeepsBothAmountsAsTheyAre() {
        paidAndSubmitted("A");
        importFiles("A", file -> CsvTamper.of(file)
                .replace(row -> true, set(NET_COLUMN, Long.toString(NET + 100)))
                .build(), UnaryOperator.identity());
        reconcile();
        assertThat(closeOpenIssues()).isEqualTo(1);
        long runId = prepare();

        writeNext(runId, 0);

        SettlementItem item = onlyItem(runId);
        assertThat(item.ourNet()).isEqualTo(AMOUNT);
        assertThat(item.ourFee()).isEqualTo(FEE);
        assertThat(item.payoutNet()).isEqualTo(NET + 100);
        assertThat(item.payoutFee()).isEqualTo(FEE);
        assertThat(item.payoutGross()).isEqualTo(AMOUNT + 100);
        assertThat(item.closedIssueCount()).isEqualTo(1);
    }

    @Test
    void heldPayoutHasZeroExpectedDeposit() {
        paidAndSubmitted("A");
        importFiles("A", file -> CsvTamper.of(file).replace(row -> true, set(STATUS_COLUMN, "HELD")).build(),
                UnaryOperator.identity());
        reconcile();
        assertThat(closeOpenIssues()).isEqualTo(1);
        long runId = prepare();

        writeNext(runId, 0);

        SettlementItem item = onlyItem(runId);
        assertThat(item.payoutStatus()).isEqualTo("HELD");
        assertThat(item.expectedDeposit()).isZero();
        assertThat(item.payoutNet()).isEqualTo(NET);
        assertThat(item.closedIssueCount()).isEqualTo(1);
    }

    @Test
    void rolledBackChunkLeavesTargetUnprocessedAndNoItem() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile();
        long runId = prepare();
        doThrow(new IllegalStateException("커밋 전 실패")).when(hooks).beforeCloseChunkCommit(anyLong(), anyInt());

        assertThatThrownBy(() -> writeNext(runId, 0)).hasMessage("커밋 전 실패");

        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isZero();
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isZero();
        assertThat(targets.findByRunIdOrderById(runId)).noneMatch(SettlementRunTarget::processed);

        reset(hooks);
        assertThat(writeNext(runId, 0)).isEqualTo(1);
        assertThat(linesOf(onlyItem(runId))).hasSize(1);
    }

    @Test
    void adjustmentTargetsComeAfterGroupsAndCopyTheAdjustment() {
        // 첫 회차에는 A 그룹만 있다. B의 파일은 확정한 뒤에 받는다
        paidAndSubmitted("A", "B");
        importAll("A");
        reconcile();
        long firstRun = prepare();
        writeAll(firstRun);
        assertThat(items.findClosedGroupItem("A", groupId("A"))).isEmpty();
        closeRun(firstRun);
        SettlementItem target = items.findClosedGroupItem("A", groupId("A")).orElseThrow();
        assertThat(target.runId()).isEqualTo(firstRun);
        SettlementItemLine line = linesOf(target).getFirst();
        SettlementAdjustment withLine = adjustments.save(SettlementAdjustment.record("adj-a", target.id(),
                line.id(), -100, "입금 차이", "op", testTime.now()));
        SettlementAdjustment withoutLine = adjustments.save(SettlementAdjustment.record("ADJ-Z", target.id(), null,
                250, "그룹 전체 조정", "op", testTime.now()));
        importAll("B");
        reconcile();
        long secondRun = prepare();

        assertThat(writeNext(secondRun, 0)).isEqualTo(1);
        assertThat(items.findByRunIdOrderById(secondRun)).extracting(SettlementItem::kind)
                .containsExactly(TargetKind.GROUP);
        assertThat(writeNext(secondRun, 1)).isEqualTo(1);
        assertThat(writeNext(secondRun, 2)).isEqualTo(1);
        assertThat(writeNext(secondRun, 3)).isZero();

        assertThat(items.findByRunIdOrderById(secondRun))
                .extracting(SettlementItem::kind, SettlementItem::sourceRef, SettlementItem::provider,
                        SettlementItem::payoutGroupId, SettlementItem::adjustmentId, SettlementItem::adjustmentRef,
                        SettlementItem::externalAcquisitionId, SettlementItem::amount, SettlementItem::reason,
                        SettlementItem::ourNet, SettlementItem::closedIssueCount)
                .containsExactly(
                        tuple(TargetKind.GROUP, "PAYOUT:B:" + groupId("B"), "B", groupId("B"), null, null, null, null,
                                null, AMOUNT, 0),
                        tuple(TargetKind.ADJUSTMENT, "ADJ:ADJ-Z", "A", groupId("A"), withoutLine.id(), "ADJ-Z", null,
                                250L, "그룹 전체 조정", null, null),
                        tuple(TargetKind.ADJUSTMENT, "ADJ:adj-a", "A", groupId("A"), withLine.id(), "adj-a",
                                line.externalAcquisitionId(), -100L, "입금 차이", null, null));
        SettlementItem adjusted = items.findByAdjustmentId(withLine.id()).orElseThrow();
        assertThat(adjusted.sourceRef()).isEqualTo("ADJ:adj-a");
        assertThat(linesOf(adjusted)).isEmpty();
        // 확정 전 회차의 그룹 항목은 조정 대상이 아니다
        assertThat(items.findClosedGroupItem("B", groupId("B"))).isEmpty();
        assertThat(targets.findByRunIdOrderById(secondRun)).allMatch(SettlementRunTarget::processed);
    }

    @Test
    void lostRunWritesNothing() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile();
        long runId = prepare();

        assertThatThrownBy(() -> runner.run(closeRequest(), run -> {
            jdbcTemplate.update("UPDATE settlement_job_run SET status = 'ABANDONED' WHERE id = ?", run.runId());
            writer.writeNext(run, runId, 0);
        })).isInstanceOf(RunLostException.class);

        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isZero();
        assertThat(targets.findByRunIdOrderById(runId)).noneMatch(SettlementRunTarget::processed);
    }

    @Test
    void sameGroupCannotBecomeItemInTwoRuns() {
        paidAndSubmitted("A");
        importAll("A");
        reconcile();
        long runId = prepare();
        writeNext(runId, 0);
        closeRun(runId);
        long otherRun = runs.save(SettlementRun.prepare(DAY, 2, "1", "op", "다른 회차", testTime.now())).id();
        SettlementItem.GroupValues values = new SettlementItem.GroupValues("A", groupId("A"), DAY.plusDays(2),
                "SCHEDULED", AMOUNT, 0L, AMOUNT, "1", new BigDecimal("0.015000"), FEE, NET, FEE, AMOUNT, NET, 0);

        assertThatThrownBy(() -> items.save(SettlementItem.group(otherRun, values, testTime.now())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("uk_settlement_item_source_ref");

        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(1);
    }
}
