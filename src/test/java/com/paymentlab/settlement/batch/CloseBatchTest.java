package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.settlement.application.AcquisitionRules;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

/** 마감 행을 묶어 넣는다(5c 설계 5.5). 입력은 SQL로 직접 넣고, 청크 크기는 설정하지 않은 기본값이다. */
@Import(StatementLog.class)
class CloseBatchTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = LedgerRows.AMOUNT;
    /** 1.5% 수수료. */
    private static final long FEE = 150;

    @Autowired
    CloseSettlementJob job;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    PayoutGroupFactsReader payoutGroupFacts;
    @Autowired
    FeePolicyReader feePolicyReader;
    @Autowired
    SettlementRunRepository runs;
    @Autowired
    SettlementItemLineRepository lines;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;

    private long count(String sql) {
        return jdbcTemplate.queryForObject(sql, Long.class);
    }

    private LedgerRows rows() {
        return new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
    }

    /** 지급 그룹 하나와 그 결제사의 원천 파일. 거래 내역, 매입 결과, 지급 예정이 모두 맞는다. */
    private final class Group {

        private final LedgerRows rows;
        private final String provider;
        private final String groupId;
        private final long transactions;
        private final long acquisitions;
        private final List<Card> cards = new ArrayList<>();

        private Group(LedgerRows rows, String provider, String groupId) {
            this.rows = rows;
            this.provider = provider;
            this.groupId = groupId;
            this.transactions = rows.file("TRANSACTIONS", provider, "LOADED");
            this.acquisitions = rows.file("ACQUISITIONS", provider, "LOADED");
        }

        private Group members(int count) {
            rows.together(() -> IntStream.range(0, count).mapToObj(i -> {
                Card card = rows.card(provider);
                rows.transaction(transactions, card, AMOUNT);
                rows.acquired(acquisitions, card, AMOUNT, groupId);
                return cards.add(card);
            }).toList());
            return this;
        }

        /** 구성 거래의 합계와 맞는 지급 예정. */
        private Group payout() {
            rows.payout(rows.file("PAYOUTS", provider, "LOADED"), provider, groupId,
                    cards.size() * (AMOUNT - FEE), cards.size() * FEE);
            return this;
        }
    }

    /** D+1에 D를 대사한다. */
    private void reconcile() {
        testTime.advance(Duration.ofDays(1));
        reconcileJob.run(DAY, "ops", "테스트");
    }

    private JobRunSummary close() {
        return job.run(DAY, "closer", "일일 마감");
    }

    private SettlementRun onlyRun() {
        List<SettlementRun> all = runs.findAll();
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    @Test
    void closesGroupLargerThanABatch() {
        Group group = new Group(rows(), "A", "G-1").members(501).payout();
        reconcile();

        JobRunSummary summary = close();

        assertThat(summary.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(summary.counts()).containsEntry("lines", 501L);
        assertThat(onlyRun().status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isEqualTo(501);
        long gross = 501 * AMOUNT;
        long fee = 501 * FEE;
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1").group("A", "G-1", DAY.plusDays(1), "SCHEDULED",
                gross, 0, gross, "0.015", fee, gross - fee, fee, gross, gross - fee, 0);
        group.cards.forEach(card -> expected.line("AQ-" + card.entryId(),
                LedgerRows.acquisitionRequestId(card.entryId()), "PURCHASE", AMOUNT, AMOUNT, true, null));
        assertThat(onlyRun().snapshotHash()).isEqualTo(expected.hash());
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
    }

    @Test
    void linesReadBackAsWritten() {
        // 결제 ID와 원장 ID가 우연히 같으면 두 열이 뒤바뀌어도 모르므로 결제 ID를 멀리 띄운다
        jdbcTemplate.execute("ALTER TABLE payment AUTO_INCREMENT = 1000000");
        LedgerRows rows = rows();
        Group group = new Group(rows, "A", "G-1").members(2);
        // 대응 청구가 없는 거래
        rows.result(group.acquisitions, "A", "ORPHAN-1", "ACQ-900001", "PURCHASE", AMOUNT, "ACQUIRED", null, "G-1");
        // 중복 매입이라 빠진 거래
        Card card = group.cards.getFirst();
        rows.result(group.acquisitions, "A", "AQ-AGAIN", LedgerRows.acquisitionRequestId(card.entryId()), "PURCHASE",
                AMOUNT, "ACQUIRED", card.extTxId(), "G-1");
        group.payout();
        reconcile();
        jdbcTemplate.queryForList("SELECT id FROM reconciliation_issue WHERE status = 'OPEN'", Long.class)
                .forEach(id -> closeService.close(id, "결제사 확인", null, "op"));

        close();

        PayoutGroupDetail detail = payoutGroupFacts.detail(new PayoutGroupKey("A", "G-1"), DAY.plusDays(1),
                feePolicyReader.byVersion("1").orElseThrow()).orElseThrow();
        assertThat(detail.members()).extracting(Member::exclusion).containsExactly(null, null,
                AcquisitionRules.Exclusion.NO_REQUEST, AcquisitionRules.Exclusion.NOT_FIRST);
        assertThat(detail.members()).filteredOn(member -> member.entryId() != null).hasSize(3)
                .allSatisfy(member -> assertThat(member.paymentId()).isNotEqualTo(member.entryId()));
        List<Long> itemIds = jdbcTemplate.queryForList("SELECT id FROM settlement_item", Long.class);
        assertThat(lines.findByItemIdInOrderById(itemIds))
                .extracting(SettlementItemLine::externalAcquisitionId, SettlementItemLine::requestId,
                        SettlementItemLine::kind, SettlementItemLine::resultAmount, SettlementItemLine::requestAmount,
                        SettlementItemLine::paymentEntryId, SettlementItemLine::paymentId,
                        SettlementItemLine::counted, SettlementItemLine::exclusion,
                        SettlementItemLine::acquisitionRecordId)
                .containsExactlyElementsOf(detail.members().stream()
                        .map(member -> tuple(member.externalAcquisitionId(),
                                member.requestId(), member.kind(), member.resultAmount(), member.requestAmount(),
                                member.entryId(), member.paymentId(), member.counted(),
                                member.exclusion() == null ? null : member.exclusion().name(), member.recordId()))
                        .toList());
    }

    @Test
    void statementCountDoesNotGrow() {
        LedgerRows rows = rows();
        new Group(rows, "A", "G-1").members(3).payout();
        reconcile();
        List<String> few = statements.capture(this::close);
        new Group(rows, "A", "G-2").members(30).payout();
        reconcileJob.run(DAY, "ops", "테스트");
        List<String> many = statements.capture(this::close);

        assertThat(count("SELECT COUNT(*) FROM settlement_run WHERE status = 'CLOSED'")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isEqualTo(33);
        assertThat(few).isNotEmpty();
        assertThat(many).hasSameSizeAs(few);
    }

    @Test
    void defaultChunkCommitsEachGroup() {
        LedgerRows rows = rows();
        new Group(rows, "A", "G-1").members(1).payout();
        new Group(rows, "B", "G-2").members(1).payout();
        reconcile();

        close();

        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(2);
        verify(hooks, times(2)).beforeCloseChunkCommit(anyLong(), anyInt());
    }
}
