package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionFactsReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import com.paymentlab.settlement.infrastructure.AuthorizationFactsReader;
import com.paymentlab.settlement.infrastructure.ReconcileTargetReader;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/** 대사의 묶음 쓰기(5c 설계 5.3, 6.3 B-9). 원장은 SQL로 직접 넣는다. */
@Import(StatementLog.class)
@TestPropertySource(properties = "settlement.reconcile.chunk-size=2")
class ReconcileBatchTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = 10_000;

    @Autowired
    ReconcileJob job;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ReconcileTargetReader targetReader;
    @Autowired
    AuthorizationFactsReader authorizationFacts;
    @Autowired
    AcquisitionFactsReader acquisitionFacts;
    @Autowired
    AcquisitionRecordReader records;
    @Autowired
    AcquisitionRequestReader requests;
    @Autowired
    IssueRecorder recorder;
    @Autowired
    BusinessCalendar calendar;
    @Autowired
    SettlementProperties base;
    @Autowired
    Clock clock;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    private LedgerRows rows;

    @BeforeEach
    void setUpRows() {
        rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
    }

    /** 거래 내역은 맞고 청구가 없어, 원장마다 매입 단계의 NOT_ACQUIRED 하나만 생기는 원장. */
    private List<Card> unrequestedCards(int count) {
        return rows.together(() -> {
            long transactions = rows.file("TRANSACTIONS", "A", "LOADED");
            return IntStream.range(0, count).mapToObj(i -> {
                Card card = rows.card("A");
                rows.transaction(transactions, card, AMOUNT);
                return card;
            }).toList();
        });
    }

    private List<String> entryIssueRefs() {
        return jdbcTemplate.queryForList(
                "SELECT source_ref FROM reconciliation_issue WHERE source_ref LIKE 'ENTRY:%' ORDER BY id",
                String.class);
    }

    private static List<String> refsOf(List<Card> cards) {
        return cards.stream().map(card -> "ENTRY:" + card.entryId()).toList();
    }

    /** 설정의 대사 묶음 크기만 바꿔 승인·매입 대사를 돌린다. */
    private void reconcile(int chunkSize) {
        SettlementProperties properties = new SettlementProperties(base.businessZone(), base.merchantId(),
                base.bankAccountRef(), base.acquisitionDueDays(), base.pendingDueDays(), base.importFile(),
                base.job(), base.close(), base.submit(), base.schedule(),
                new SettlementProperties.Reconcile(chunkSize));
        List<StageReconciler> reconcilers = List.of(
                new AuthorizationReconciler(authorizationFacts, recorder, properties),
                new AcquisitionReconciler(acquisitionFacts, records, requests, recorder, properties));
        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), run -> {
            ReconcileTargets targets = targetReader.collect(DAY, null);
            ReconcileScope scope = new ReconcileScope(DAY, calendar.today(clock), testTime.now(), run);
            reconcilers.forEach(reconciler -> reconciler.reconcile(targets, scope));
        });
    }

    @Test
    void failureKeepsEarlierChunks() {
        List<Card> cards = unrequestedCards(5);
        // 둘째 매입 묶음의 둘째 저장이 실패한다
        jdbcTemplate.execute("ALTER TABLE reconciliation_issue ADD CONSTRAINT chk_test_batch_fail"
                + " CHECK (source_ref <> 'ENTRY:" + cards.get(3).entryId() + "')");
        try {
            assertThatThrownBy(() -> job.run(DAY, "ops", "테스트"))
                    .hasStackTraceContaining("chk_test_batch_fail");
        } finally {
            jdbcTemplate.execute("ALTER TABLE reconciliation_issue DROP CHECK chk_test_batch_fail");
        }

        assertThat(entryIssueRefs()).containsExactlyElementsOf(refsOf(cards.subList(0, 2)));
        assertThat(jdbcTemplate.queryForList("SELECT status FROM settlement_job_run", String.class))
                .containsExactly("FAILED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM import_file WHERE reconciled_at IS NOT NULL",
                Long.class)).isZero();

        job.run(DAY, "ops", "테스트");

        assertThat(entryIssueRefs()).containsExactlyElementsOf(refsOf(cards));
    }

    /** ID와 시각을 뺀 이슈 행. 만든 순서대로다. */
    private List<String> issueRows() {
        return jdbcTemplate.query("""
                SELECT stage, source_ref, issue_type, status, expected_amount, actual_amount, difference, provider,
                       payment_id, business_date, detail, resolution_ref
                FROM reconciliation_issue ORDER BY id""", (rs, rowNum) -> {
            List<String> values = new ArrayList<>();
            for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                values.add(rs.getString(column));
            }
            return String.join("|", values.stream().map(String::valueOf).toList());
        });
    }

    @Test
    void chunkSizeDoesNotChangeResult() {
        rows.together(() -> {
            long transactions = rows.file("TRANSACTIONS", "A", "LOADED");
            long acquisitions = rows.file("ACQUISITIONS", "A", "LOADED");
            // 불일치 없음
            Card clean = rows.card("A");
            rows.transaction(transactions, clean, AMOUNT);
            rows.acquired(acquisitions, clean, AMOUNT, null);
            // 거래 내역 누락
            rows.acquired(acquisitions, rows.card("A"), AMOUNT, null);
            // 거래 금액 차이
            Card authorizationAmount = rows.card("A");
            rows.transaction(transactions, authorizationAmount, AMOUNT + 100);
            rows.acquired(acquisitions, authorizationAmount, AMOUNT, null);
            // 청구 없음
            rows.transaction(transactions, rows.card("A"), AMOUNT);
            // 매입 금액 차이
            Card acquisitionAmount = rows.card("A");
            rows.transaction(transactions, acquisitionAmount, AMOUNT);
            rows.acquired(acquisitions, acquisitionAmount, AMOUNT - 100, null);
            // 매입 결과 중복
            Card duplicate = rows.card("A");
            rows.transaction(transactions, duplicate, AMOUNT);
            rows.acquired(acquisitions, duplicate, AMOUNT, null);
            rows.result(acquisitions, "A", "AQ-DUP", "ACQ-" + duplicate.entryId(), "PURCHASE", AMOUNT,
                    "ACQUIRED", duplicate.extTxId(), null);
            // 청구도 거래 내역도 없는 원장, 대응 청구 없는 결과
            rows.card("A");
            rows.result(acquisitions, "A", "AQ-ORPHAN-1", "ACQ-999998", "PURCHASE", AMOUNT,
                    "ACQUIRED", "EXT-X", null);
            rows.result(acquisitions, "A", "AQ-ORPHAN-2", "ACQ-999999", "PURCHASE", AMOUNT,
                    "ACQUIRED", "EXT-Y", null);
            return null;
        });

        reconcile(1);
        List<String> oneByOne = issueRows();
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        reconcile(2);
        List<String> pairs = issueRows();
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        reconcile(500);

        assertThat(oneByOne).hasSizeGreaterThanOrEqualTo(8);
        assertThat(pairs).containsExactlyElementsOf(oneByOne);
        assertThat(issueRows()).containsExactlyElementsOf(oneByOne);
    }

    @Test
    void chunkLargerThanSqlBatchIsSplit() {
        List<Card> cards = unrequestedCards(SqlBatches.SIZE + 1);

        List<String> sent = statements.capture(() -> reconcile(1_000));
        // 두 번째는 기존 이슈가 있어 그 조회도 500개를 넘긴다
        List<String> again = statements.capture(() -> reconcile(1_000));

        assertThat(StatementLog.longestInList(sent)).isEqualTo(SqlBatches.SIZE);
        assertThat(StatementLog.longestInList(again)).isEqualTo(SqlBatches.SIZE);
        assertThat(entryIssueRefs()).containsExactlyElementsOf(refsOf(cards));
    }
}
