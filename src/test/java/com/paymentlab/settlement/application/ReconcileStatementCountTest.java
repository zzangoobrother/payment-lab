package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.ReconcileTargetReader;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;

/** 묶음 하나 안에서는 SQL 문장 수가 거래 수를 따라 늘지 않는다(5c 설계 6.3 B-8). 기본 묶음 500이다. */
@Import(StatementLog.class)
class ReconcileStatementCountTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = 10_000;

    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ReconcileTargetReader targetReader;
    @Autowired
    AuthorizationReconciler authorization;
    @Autowired
    AcquisitionReconciler acquisition;
    @Autowired
    BusinessCalendar calendar;
    @Autowired
    Clock clock;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    ReconcileJob job;
    @Autowired
    FeePolicyReader feePolicies;

    private LedgerRows rows;

    @BeforeEach
    void setUpRows() {
        rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
    }

    /** 대상 수집, 승인 대사, 매입 대사가 각각 보낸 문장. */
    private record Sent(List<String> collect, List<String> authorization, List<String> acquisition) {

        List<String> selects() {
            List<String> all = new ArrayList<>(collect);
            all.addAll(authorization);
            all.addAll(acquisition);
            return all.stream().filter(sql -> sql.strip().toLowerCase(Locale.ROOT).startsWith("select")).toList();
        }
    }

    /** 지급 그룹 하나(G-1)에 원장 count건이 있고 원천, 지급 예정, 입금이 모두 맞는 입력으로 대사 작업을 돌린다. */
    private List<String> wholeJob(int count) {
        cleanCards(rows.file("TRANSACTIONS", "A", "LOADED"), rows.file("ACQUISITIONS", "A", "LOADED"), count);
        long gross = count * AMOUNT;
        long fee = FeePolicy.feeOf(gross, feePolicies.applicableOn(DAY).rateOf("A").orElseThrow());
        rows.payout(rows.file("PAYOUTS", "A", "LOADED"), "A", "G-1", gross - fee, fee);
        rows.deposit(rows.file("DEPOSITS", "BANK-001", "LOADED"), "A", "G-1", gross - fee);
        // 두 실행 모두 반영하지 않은 정책이 있는 상태에서 시작해 정책 때문에 보내는 문장이 같게 한다
        jdbcTemplate.update("UPDATE settlement_policy_version SET reconciled_at = NULL");
        // 원장이 없는 결제사 B의 파일도 있어야 원천 도착 이슈가 생기지 않는다
        for (String type : List.of("TRANSACTIONS", "ACQUISITIONS", "PAYOUTS")) {
            rows.file(type, "B", "LOADED");
        }
        List<String> sent = statements.capture(() -> job.run(DAY, "ops", "테스트"));
        assertThat(issueCount()).isZero();
        return sent;
    }

    @Test
    void wholeJobDoesNotGrow() {
        List<String> few = wholeJob(3);
        // 두 실행이 같은 처음 상태(원장 없음, 지난 대사 없음)에서 시작하게 한다
        for (String table : List.of("deposit_record", "payout_record", "acquisition_record",
                "provider_transaction_record", "import_file", "acquisition_request", "settlement_job_run",
                "payment_entry", "payment_attempt", "payment_leg", "payment")) {
            jdbcTemplate.execute("DELETE FROM " + table);
        }
        setUpRows();
        List<String> many = wholeJob(30);

        assertThat(few).isNotEmpty();
        assertThat(many).hasSameSizeAs(few);
    }

    private Sent reconcile() {
        List<Sent> sent = new ArrayList<>();
        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), run -> {
            List<ReconcileTargets> targets = new ArrayList<>();
            List<String> collect = statements.capture(() -> targets.add(targetReader.collect(DAY, null)));
            ReconcileScope scope = new ReconcileScope(DAY, calendar.today(clock), testTime.now(), run);
            sent.add(new Sent(collect,
                    statements.capture(() -> authorization.reconcile(targets.getFirst(), scope)),
                    statements.capture(() -> acquisition.reconcile(targets.getFirst(), scope))));
        });
        return sent.getFirst();
    }

    private void cleanCards(long transactions, long acquisitions, int count) {
        rows.together(() -> {
            for (int i = 0; i < count; i++) {
                Card card = rows.card("A");
                rows.transaction(transactions, card, AMOUNT);
                rows.acquired(acquisitions, card, AMOUNT, "G-1");
            }
            return null;
        });
    }

    private void orphans(long acquisitions, int from, int count) {
        rows.together(() -> {
            for (int i = from; i < from + count; i++) {
                rows.result(acquisitions, "A", "AQ-" + i, "ACQ-" + (900_000 + i), "PURCHASE", AMOUNT,
                        "ACQUIRED", "EXT-" + i, null);
            }
            return null;
        });
    }

    private long issueCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM reconciliation_issue", Long.class);
    }

    @Test
    void stageStatementsDoNotGrow() {
        long transactions = rows.file("TRANSACTIONS", "A", "LOADED");
        long acquisitions = rows.file("ACQUISITIONS", "A", "LOADED");
        cleanCards(transactions, acquisitions, 3);
        Sent few = reconcile();
        cleanCards(transactions, acquisitions, 27);
        Sent many = reconcile();

        assertThat(issueCount()).isZero();
        assertThat(few.collect()).isNotEmpty();
        assertThat(few.authorization()).isNotEmpty();
        assertThat(few.acquisition()).isNotEmpty();
        assertThat(many.collect()).hasSameSizeAs(few.collect());
        assertThat(many.authorization()).hasSameSizeAs(few.authorization());
        assertThat(many.acquisition()).hasSameSizeAs(few.acquisition());
    }

    @Test
    void orphanReadsDoNotGrow() {
        long acquisitions = rows.file("ACQUISITIONS", "A", "LOADED");
        orphans(acquisitions, 0, 3);
        Sent few = reconcile();
        // 기존 ACQREC 이슈를 수집하는 두 번째 대사
        Sent fewAgain = reconcile();
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        orphans(acquisitions, 3, 27);
        Sent many = reconcile();
        Sent manyAgain = reconcile();

        assertThat(issueCount()).isEqualTo(30);
        assertThat(few.selects()).isNotEmpty();
        assertThat(many.selects()).hasSameSizeAs(few.selects());
        assertThat(manyAgain.selects()).hasSameSizeAs(fewAgain.selects());
    }
}
