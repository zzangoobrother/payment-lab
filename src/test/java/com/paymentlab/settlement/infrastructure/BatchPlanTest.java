package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.AuthKey;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.ReconcileScope;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.StatementLog;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 대량 적재 직후처럼 저장된 통계가 0행이어도 묶음 IN 조회가 키만큼만 읽는 계획을 쓰는지 본다({@link SqlBatches}).
 * 실제 조회 메서드를 실행해 보낸 SQL을 받아 EXPLAIN한다. 한 줄은 "테이블 접근방식 인덱스 키길이"이고 순서는 조인
 * 순서다.
 */
@Import(StatementLog.class)
class BatchPlanTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final int ROWS = 2_000;
    /** 가운데의 500건을 키로 쓴다. */
    private static final int FIRST_KEY = 501;
    private static final List<String> TABLES = List.of("payment", "payment_leg", "payment_attempt", "payment_entry",
            "acquisition_request", "acquisition_record", "provider_transaction_record", "reconciliation_issue",
            "deposit_record", "import_file");

    @Autowired
    ReconcileTargetReader targetReader;
    @Autowired
    AcquisitionRecordReader acquisitionReader;
    @Autowired
    TransactionRecordReader transactionReader;
    @Autowired
    CardLedgerReader ledgerReader;
    @Autowired
    AuthorizationFactsReader authorizationReader;
    @Autowired
    AcquisitionRequestReader requestReader;
    @Autowired
    GroupIssueReader groupIssueReader;
    @Autowired
    PayoutGroupFactsReader groupReader;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    AcquisitionRecordRepository acquisitionRecords;
    @Autowired
    ProviderTransactionRecordRepository transactionRecords;
    @Autowired
    DepositRecordRepository deposits;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    @BeforeEach
    void loadRowsAndZeroStatistics() throws SQLException {
        // 배경 통계 갱신이 0으로 만든 값을 되돌리지 않게 먼저 끈다
        asRoot(TABLES.stream().map(table -> "ALTER TABLE " + table + " STATS_AUTO_RECALC = 0").toList());
        load();
        String names = String.join("','", TABLES);
        asRoot(List.of(
                "UPDATE mysql.innodb_table_stats SET n_rows = 0, clustered_index_size = 1,"
                        + " sum_of_other_index_sizes = 1 WHERE database_name = '" + MYSQL.getDatabaseName()
                        + "' AND table_name IN ('" + names + "')",
                "UPDATE mysql.innodb_index_stats SET stat_value = 0 WHERE database_name = '"
                        + MYSQL.getDatabaseName() + "' AND stat_name LIKE 'n_diff%' AND table_name IN ('" + names
                        + "')",
                "FLUSH TABLES " + String.join(", ", TABLES)));
    }

    /** 다른 테스트가 영향받지 않게 넣은 행을 지우고 통계를 다시 만든다. */
    @AfterEach
    void restoreStatistics() throws SQLException {
        for (String table : List.of("reconciliation_issue", "acquisition_record", "provider_transaction_record",
                "deposit_record", "import_file", "acquisition_request", "payment_entry", "payment_attempt",
                "payment_leg", "payment")) {
            jdbcTemplate.execute("DELETE FROM " + table);
        }
        List<String> sqls = new ArrayList<>(
                TABLES.stream().map(table -> "ALTER TABLE " + table + " STATS_AUTO_RECALC = DEFAULT").toList());
        sqls.add("ANALYZE TABLE " + String.join(", ", TABLES));
        asRoot(sqls);
    }

    private void asRoot(List<String> sqls) throws SQLException {
        try (Connection root = mockDbConnection(MYSQL.getDatabaseName());
                Statement statement = root.createStatement()) {
            for (String sql : sqls) {
                statement.execute(sql);
            }
        }
    }

    /** ID가 i인 결제, Leg, 승인 시도, 원장, 청구, 매입 결과, 거래 내역, 이슈, 입금을 ROWS개씩 넣는다. */
    private void load() {
        LedgerRows rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
        long txFile = rows.file("TRANSACTIONS", "A", "LOADED");
        long acqFile = rows.file("ACQUISITIONS", "A", "LOADED");
        long depositFile = rows.file("DEPOSITS", "BANK", "LOADED");
        LocalDateTime now = rows.now();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            insert("payment", List.of("id", "order_ref", "channel", "member_id", "amount", "currency", "status",
                    "version", "created_at", "updated_at"),
                    i -> new Object[] {i, "O-" + i, "ONLINE", 1, 100, "KRW", "PAID", 0, now, now});
            insert("payment_leg", List.of("id", "payment_id", "method", "amount", "status", "version"),
                    i -> new Object[] {i, i, "CARD", 100, "PAID", 0});
            insert("payment_attempt", List.of("id", "leg_id", "operation", "attempt_no", "provider",
                    "merchant_request_id", "ext_tx_id", "amount", "status", "version", "created_at", "updated_at"),
                    i -> new Object[] {i, i, "AUTHORIZE", 1, "A", "PAY-" + i, "EXT-" + i, 100, "SUCCEEDED", 0, now,
                            now});
            insert("payment_entry", List.of("id", "leg_id", "attempt_id", "action", "amount", "source_ref",
                    "created_at"), i -> new Object[] {i, i, i, "AUTHORIZE", 100, "E-" + i, now});
            insert("acquisition_request", List.of("id", "request_id", "payment_entry_id", "kind", "provider",
                    "merchant_id", "amount", "status", "business_date", "submit_count", "version", "created_at",
                    "updated_at"),
                    i -> new Object[] {i, "ACQ-" + i, i, "PURCHASE", "A", "M001", 100, "ACCEPTED", DAY, 1, 0, now,
                            now});
            insert("acquisition_record", List.of("id", "provider", "external_acquisition_id", "request_id", "kind",
                    "amount", "status", "acquired_at", "business_date", "preceded_submission", "payout_group_id",
                    "import_file_id", "line_no"),
                    i -> new Object[] {i, "A", "AQ-" + i, "ACQ-" + i, "PURCHASE", 100, "ACQUIRED", now, DAY, false,
                            i >= FIRST_KEY && i < FIRST_KEY + SqlBatches.SIZE ? "G-1" : "G-2", acqFile, i});
            insert("provider_transaction_record", List.of("id", "provider", "kind", "ext_tx_id",
                    "merchant_request_id", "amount", "occurred_at", "business_date", "import_file_id", "line_no"),
                    i -> new Object[] {i, "A", "AUTH", "EXT-" + i, "PAY-" + i, 100, now, DAY, txFile, i});
            insert("reconciliation_issue", List.of("id", "stage", "source_ref", "issue_type", "status",
                    "business_date", "first_seen_at", "last_seen_at", "version"),
                    i -> new Object[] {i, "ACQUISITION", "ENTRY:" + i, "NOT_ACQUIRED", "OPEN", DAY, now, now, 0});
            insert("deposit_record", List.of("id", "bank_account_ref", "bank_transaction_id", "payout_ref",
                    "actual_date", "amount", "import_file_id", "line_no"),
                    i -> new Object[] {i, "BANK-001", "BT-" + i, "PAYOUT:A:G-" + i, DAY, 100, depositFile, i});
        });
    }

    private void insert(String table, List<String> columns, IntFunction<Object[]> row) {
        SqlBatches.insert(jdbcTemplate, table, columns,
                IntStream.rangeClosed(1, ROWS).mapToObj(row).toList());
    }

    private static List<Long> ids() {
        return IntStream.range(FIRST_KEY, FIRST_KEY + SqlBatches.SIZE).mapToObj(Long::valueOf).toList();
    }

    private static List<String> keys(String prefix) {
        return ids().stream().map(id -> prefix + id).toList();
    }

    /** work가 보낸 SQL 가운데 marker가 들고 자리표시자가 args만큼인 첫 문장을 args로 EXPLAIN한다. */
    private List<String> plan(Runnable work, String marker, Object... args) {
        String sql = statements.capture(work).stream()
                .filter(statement -> statement.contains(marker)
                        && statement.chars().filter(c -> c == '?').count() == args.length)
                .findFirst()
                .orElseThrow(() -> new AssertionError("그런 문장을 보내지 않았다: " + marker));
        return jdbcTemplate.query("EXPLAIN FORMAT=TRADITIONAL " + sql,
                (rs, rowNum) -> String.join(" ", rs.getString("table"), rs.getString("type"), rs.getString("key"),
                        rs.getString("key_len")),
                args);
    }

    /** 앞의 값 뒤에 키 목록을 붙인 인자. */
    private static Object[] args(List<?> keys, Object... first) {
        return Stream.concat(Stream.of(first), keys.stream()).toArray();
    }

    @Test
    void payoutGroupsOfEntriesStartFromRequestsOfThoseEntries() {
        assertThat(plan(() -> targetReader.collect(DAY, null), "SELECT DISTINCT", ids().toArray()))
                .containsExactly("q range uk_acquisition_request_entry 8",
                        "r ref idx_acquisition_record_request 324", "f eq_ref PRIMARY 8");
    }

    @Test
    void authKeysReadOnlyThoseEntries() {
        assertThat(plan(() -> targetReader.findAuthKeys(new LinkedHashSet<>(ids())), "SELECT", ids().toArray()))
                .containsExactly("e range PRIMARY 8", "a eq_ref PRIMARY 8");
    }

    @Test
    void acquisitionRecordsByRequestIdsUseProviderAndRequestId() {
        List<String> requestIds = keys("ACQ-");

        assertThat(plan(() -> assertThat(acquisitionReader.loadedByRequestIds("A", requestIds)).hasSize(500),
                "FROM acquisition_record", args(requestIds, "A")))
                .containsExactly("r range idx_acquisition_record_request 324", "f eq_ref PRIMARY 8");
    }

    @Test
    void acquisitionRecordsByIdsUsePrimaryKey() {
        assertThat(plan(() -> assertThat(acquisitionReader.loadedByIds(ids())).hasSize(500),
                "FROM acquisition_record", ids().toArray()))
                .containsExactly("r range PRIMARY 8", "f eq_ref PRIMARY 8");
    }

    @Test
    void acquisitionRecordsByExternalIdsUseUniqueKey() {
        List<String> externalIds = keys("AQ-");

        assertThat(plan(() -> assertThat(acquisitionReader.loadedByExternalIds("A", externalIds)).hasSize(500),
                "FROM acquisition_record", args(externalIds, "A")))
                .containsExactly("r range uk_acquisition_record 324", "f eq_ref PRIMARY 8");
    }

    @Test
    void transactionRecordsByRequestIdsUseRequestIndex() {
        List<String> requestIds = keys("PAY-");

        assertThat(plan(() -> assertThat(transactionReader.loadedByRequestIds("A", "AUTH", requestIds)).hasSize(500),
                "FROM provider_transaction_record", args(requestIds, "A", "AUTH")))
                .containsExactly("r range idx_provider_transaction_request 358", "f eq_ref PRIMARY 8");
    }

    @Test
    void ledgerEntriesAreReadFromThoseEntries() {
        assertThat(plan(() -> assertThat(ledgerReader.findEntries(ids())).hasSize(500), "FROM payment_entry e",
                ids().toArray()))
                .containsExactly("e range PRIMARY 8", "a eq_ref PRIMARY 8", "l eq_ref PRIMARY 8",
                        "auth eq_ref uk_payment_entry_leg_action_cancel 83", "auth_attempt eq_ref PRIMARY 8");
    }

    @Test
    void ledgerEntryIdsByLegUseLegAndAction() {
        assertThat(plan(() -> assertThat(ledgerReader.findAuthorizationEntryIds(ids())).hasSize(500),
                "SELECT leg_id", Stream.concat(ids().stream(), Stream.of("AUTHORIZE")).toArray()))
                .containsExactly("payment_entry range uk_payment_entry_leg_action_cancel 74");
    }

    @Test
    void fullCancelsByLegReadOnlyThoseLegs() {
        assertThat(plan(() -> assertThat(ledgerReader.findFullCancels(ids())).isEmpty(), "SELECT leg_id",
                ids().toArray()))
                .containsExactly("payment_entry range uk_payment_entry_leg_action_cancel 8");
    }

    @Test
    void attemptsByRequestIdsStartFromThoseRequestIds() {
        List<AuthKey> keys = keys("PAY-").stream().map(id -> new AuthKey("A", "AUTH", id)).toList();
        ReconcileScope scope = new ReconcileScope(DAY, DAY, testTime.now(), null);

        assertThat(plan(() -> authorizationReader.readAll(keys, scope, authorizationReader.loadedTransactionDates()),
                "FROM payment_attempt a", args(keys("PAY-"), "A", "A", "AUTHORIZE")))
                .containsExactly("a range uk_payment_attempt_provider_request 324", "l eq_ref PRIMARY 8",
                        "e ref fk_payment_entry_attempt 9", "auth eq_ref uk_payment_entry_leg_action_cancel 83",
                        "auth_attempt eq_ref PRIMARY 8");
    }

    @Test
    void requestsByEntryIdsUseUniqueEntryKey() {
        assertThat(plan(() -> assertThat(requestReader.byEntryIds(ids())).hasSize(500), "FROM acquisition_request",
                ids().toArray()))
                .containsExactly("acquisition_request range uk_acquisition_request_entry 8");
    }

    @Test
    void requestsByRequestIdsUseUniqueRequestKey() {
        List<String> requestIds = keys("ACQ-");

        assertThat(plan(() -> assertThat(requestReader.byRequestIds(requestIds)).hasSize(500),
                "FROM acquisition_request", requestIds.toArray()))
                .containsExactly("acquisition_request range uk_acquisition_request_request_id 258");
    }

    @Test
    void groupIssuesBySourceRefsUseUniqueKey() {
        PayoutGroupKey group = new PayoutGroupKey("A", "G-1");
        PayoutGroupDetail detail = groupReader.detail(group, DAY).orElseThrow();
        List<String> sourceRefs = detail.members().stream().map(member -> "ENTRY:" + member.entryId()).toList();
        assertThat(sourceRefs).hasSize(500);

        assertThat(plan(() -> groupIssueReader.attachedTo(group, detail), "source_ref IN",
                args(sourceRefs, "ACQUISITION")))
                .containsExactly("reconciliation_issue range uk_reconciliation_issue 1668");
    }

    @Test
    void recorderIssuesBySourceRefsUseUniqueKey() {
        List<String> sourceRefs = keys("ENTRY:");

        assertThat(plan(() -> assertThat(issues.findByStageAndSourceRefIn(IssueStage.ACQUISITION, sourceRefs))
                .hasSize(500), "from reconciliation_issue", args(sourceRefs, "ACQUISITION")))
                .containsExactly("reconciliation_issue range uk_reconciliation_issue 1668");
    }

    @Test
    void loaderReadsExistingAcquisitionsByUniqueKey() {
        List<String> externalIds = keys("AQ-");

        assertThat(plan(() -> assertThat(
                acquisitionRecords.findByProviderAndExternalAcquisitionIdIn("A", externalIds)).hasSize(500),
                "from acquisition_record", args(externalIds, "A")))
                .containsExactly("acquisition_record range uk_acquisition_record 324");
    }

    @Test
    void loaderReadsExistingTransactionsByUniqueKey() {
        List<String> extTxIds = keys("EXT-");

        assertThat(plan(() -> assertThat(
                transactionRecords.findByProviderAndKindAndExtTxIdIn("A", "AUTH", extTxIds)).hasSize(500),
                "from provider_transaction_record", args(extTxIds, "A", "AUTH")))
                .containsExactly("provider_transaction_record range uk_provider_transaction 358");
    }

    @Test
    void depositsByKeysUseUniqueKey() {
        List<String> transactionIds = keys("BT-");

        assertThat(plan(() -> assertThat(deposits.findLoadedByKeys("BANK-001", transactionIds)).hasSize(500),
                "from deposit_record", args(transactionIds, "BANK-001")))
                .containsExactly("r range uk_deposit_record_bank_transaction 388", "f eq_ref PRIMARY 8");
    }
}
