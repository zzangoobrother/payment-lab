package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** V14(이슈가 OPEN이 된 시각, 설계 5.8)가 기존 이슈 행을 비워 두고 인덱스를 더하는지 검증한다. */
class V14MigrationTest extends IntegrationTest {

    private static final String USER = "root";

    @Autowired
    ReconciliationIssueRepository issues;

    private static String baseUrl() {
        return MYSQL.getJdbcUrl().replaceFirst("/[^/?]*(\\?.*)?$", "/");
    }

    @FunctionalInterface
    private interface DbBody {
        void run(Connection c, Statement st) throws Exception;
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure().dataSource(url, USER, MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    /** 새 DB를 만들고 V13까지 적용한 상태에서 before를 실행하고, V14까지 적용한 뒤 after를 실행한다. */
    private void withMigratedDb(DbBody before, DbBody after) throws Exception {
        String db = "v14_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = MYSQL.getPassword();
        try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl() + db;
            flyway(url, "13").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                before.run(c, st);
            }
            flyway(url, "14").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                after.run(c, st);
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                    Statement st = admin.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db);
            }
        }
    }

    private static String insertIssue(String sourceRef, IssueStatus status) {
        boolean ended = status == IssueStatus.RESOLVED || status == IssueStatus.CLOSED;
        return "INSERT INTO reconciliation_issue (stage, source_ref, issue_type, status, expected_amount,"
                + " actual_amount, difference, provider, payment_id, business_date, detail, first_seen_at,"
                + " last_seen_at, resolved_at, resolution_ref, version) VALUES ('ACQUISITION', '" + sourceRef
                + "', 'ACQUISITION_AMOUNT_MISMATCH', '" + status + "', 100, 90, -10, 'A', 1, '2026-12-16', '차이',"
                + " '2026-12-16 01:00:00.000000', '2026-12-16 01:00:00.000000', "
                + (ended ? "'2026-12-16 02:00:00.000000', 'TX:1'" : "NULL, NULL") + ", 0)";
    }

    private static List<Map<String, Object>> rows(Statement st) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT * FROM reconciliation_issue ORDER BY id")) {
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.put(rs.getMetaData().getColumnName(i), rs.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static List<String> indexColumns(Statement st, String table, String index) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT column_name FROM information_schema.statistics"
                + " WHERE table_schema = DATABASE() AND table_name = '" + table + "' AND index_name = '" + index
                + "' ORDER BY seq_in_index")) {
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
        }
        return columns;
    }

    @Test
    void existingRowsHaveNoOpenedAt() throws Exception {
        List<Map<String, Object>> before = new ArrayList<>();
        withMigratedDb((c, st) -> {
            for (IssueStatus status : IssueStatus.values()) {
                st.execute(insertIssue("ENTRY:" + status, status));
            }
            before.addAll(rows(st));
        }, (c, st) -> {
            List<Map<String, Object>> after = rows(st);

            assertThat(after).hasSize(4).allSatisfy(row -> {
                assertThat(row).containsKey("opened_at");
                assertThat(row.remove("opened_at")).isNull();
            });
            assertThat(after).isEqualTo(before);
        });
    }

    @Test
    void indexesExist() throws Exception {
        withMigratedDb((c, st) -> {
        }, (c, st) -> {
            assertThat(indexColumns(st, "reconciliation_issue", "idx_reconciliation_issue_opened_resolved"))
                    .containsExactly("opened_at", "resolved_at");
            assertThat(indexColumns(st, "point_reservation", "idx_point_reservation_status_created"))
                    .containsExactly("status", "created_at");
        });
    }

    @Test
    void openedAtIsStoredWhenWaitingBecomesOpen() {
        jdbcTemplate.execute(insertIssue("ENTRY:1", IssueStatus.WAITING));
        ReconciliationIssue issue = issues.findAll().getFirst();
        Instant later = TestTime.BASE_TIME.plusSeconds(3_600);

        issue.observe(new Verdict.Raise(IssueStatus.OPEN, 100L, 90L, "기한 경과", "A", 1L), later);
        issues.saveAndFlush(issue);

        assertThat(issues.findById(issue.id()).orElseThrow().openedAt()).isEqualTo(later);
    }

    @Test
    void legacyOpenIssueStaysEmptyWhenSeenAgain() {
        jdbcTemplate.execute(insertIssue("ENTRY:1", IssueStatus.OPEN));
        ReconciliationIssue issue = issues.findAll().getFirst();
        Instant later = TestTime.BASE_TIME.plusSeconds(3_600);

        issue.observe(new Verdict.Raise(IssueStatus.OPEN, 100L, 80L, "다시", "A", 1L), later);
        issues.saveAndFlush(issue);

        ReconciliationIssue saved = issues.findById(issue.id()).orElseThrow();
        assertThat(saved.lastSeenAt()).isEqualTo(later);
        assertThat(saved.openedAt()).isNull();
    }
}
