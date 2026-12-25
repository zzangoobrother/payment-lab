package com.paymentlab.settlement.infrastructure;

import static com.paymentlab.support.IntegrationTest.mockDbConnection;
import static com.paymentlab.support.IntegrationTest.sharedMysql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 공용 MySQL에 별도 스키마를 만들어, 이전 버전 데이터가 있는 상태에서 V10·V11·V12를 올려 본다(4b 설계 5.3, 4c 설계 5.2, 4d 설계 5.2). */
class SettlementMigrationTest {

    private static final String SCHEMA = "mig_v10";

    private Connection connection;
    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createSchemaAtV9() throws SQLException {
        try (Connection admin = mockDbConnection(sharedMysql().getDatabaseName())) {
            JdbcTemplate adminJdbc = new JdbcTemplate(new SingleConnectionDataSource(admin, true));
            adminJdbc.execute("DROP DATABASE IF EXISTS " + SCHEMA);
            adminJdbc.execute("CREATE DATABASE " + SCHEMA);
        }
        connection = mockDbConnection(SCHEMA);
        dataSource = new SingleConnectionDataSource(connection, true);
        jdbc = new JdbcTemplate(dataSource);
        flyway().target("9").load().migrate();
    }

    @AfterEach
    void dropSchema() throws SQLException {
        try (Connection closing = connection) {
            jdbc.execute("DROP DATABASE IF EXISTS " + SCHEMA);
        }
    }

    @Test
    void v10FailsAndChangesNothingWhenLoadingFileExists() {
        insertFile("TRANSACTIONS", "a", "LOADING");

        assertThatThrownBy(() -> flyway().target("10").load().migrate()).isInstanceOf(FlywayException.class)
                .hasMessageContaining("chk_import_file_v10_no_loading");

        assertThat(columnCount("import_file", "completeness")).isZero();
        assertThat(columnCount("acquisition_record", "payout_group_id")).isZero();
        assertThat(tableCount("payout_record")).isZero();

        // 4a 버전에서 파일을 끝낸 상태를 만들고 다시 올린다
        jdbc.update("UPDATE import_file SET status = 'LOADED'");
        flyway().target("10").load().repair();
        flyway().target("10").load().migrate();

        assertThat(jdbc.queryForObject("SELECT completeness FROM import_file", String.class)).isEqualTo("FINAL");
    }

    @Test
    void v10FillsCompletenessOfExistingFiles() {
        insertFile("TRANSACTIONS", "a", "LOADED");
        insertFile("ACQUISITIONS", "b", "LOADED");
        insertFile("TRANSACTIONS", "c", "REJECTED");
        insertFile("ACQUISITIONS", "d", "REJECTED");

        flyway().target("10").load().migrate();

        assertThat(jdbc.queryForList("SELECT completeness FROM import_file ORDER BY id", String.class))
                .containsExactly("FINAL", "PARTIAL", null, null);
    }

    @Test
    void v10SeedsOneActivePolicyWithBothProviders() {
        flyway().target("10").load().migrate();

        assertThat(jdbc.queryForList("SELECT version FROM settlement_policy_version WHERE active", String.class))
                .containsExactly("1");
        assertThat(jdbc.queryForList("SELECT provider, fee_rate FROM settlement_fee_rule WHERE version = '1'"
                + " ORDER BY provider"))
                .extracting(row -> row.get("provider"), row -> row.get("fee_rate"))
                .containsExactly(tuple("A", new BigDecimal("0.015000")), tuple("B", new BigDecimal("0.015000")));
    }

    @Test
    void v11FailsAndChangesNothingWhenInactivePolicyVersionExists() {
        flyway().target("10").load().migrate();
        jdbc.update("INSERT INTO settlement_policy_version (version, active, created_at)"
                + " VALUES ('0', FALSE, '2026-12-17 00:00:00')");

        assertThatThrownBy(() -> flyway().load().migrate()).isInstanceOf(FlywayException.class)
                .hasMessageContaining("chk_settlement_policy_version_v11_all_active");

        assertThat(columnCount("settlement_policy_version", "effective_from")).isZero();
        assertThat(tableCount("settlement_run")).isZero();

        jdbc.update("DELETE FROM settlement_policy_version WHERE version = '0'");
        flyway().load().repair();
        flyway().load().migrate();

        assertThat(columnCount("settlement_policy_version", "effective_from")).isEqualTo(1);
        assertThat(tableCount("settlement_run")).isEqualTo(1);
    }

    @Test
    void v11AlignsFeeRuleVersionBytesWithPolicyVersion() {
        flyway().target("10").load().migrate();
        // V10의 정렬은 대소문자를 구분하지 않아 요율 행의 'seed'가 버전 행 'Seed'의 외래키를 만족한다
        jdbc.update("DELETE FROM settlement_fee_rule");
        jdbc.update("UPDATE settlement_policy_version SET version = 'Seed' WHERE version = '1'");
        jdbc.update("INSERT INTO settlement_fee_rule (version, provider, fee_rate)"
                + " VALUES ('seed', 'A', 0.015000), ('Seed', 'B', 0.015000)");

        flyway().load().migrate();

        assertThat(jdbc.queryForList("SELECT BINARY r.version = BINARY v.version FROM settlement_fee_rule r"
                + " JOIN settlement_policy_version v ON r.version = v.version ORDER BY r.provider", Boolean.class))
                .containsExactly(true, true);
        assertThat(jdbc.queryForList("SELECT version FROM settlement_fee_rule ORDER BY provider", String.class))
                .containsExactly("Seed", "Seed");
    }

    @Test
    void v11KeepsSeedFromEpochAndAlreadyReconciled() {
        flyway().load().migrate();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_policy_version WHERE version = '1'"
                + " AND effective_from = '1970-01-01' AND reconciled_at = created_at"
                + " AND registered_by = 'migration' AND reason = 'V10 시드'", Long.class)).isEqualTo(1);
        assertThat(columnCount("settlement_policy_version", "active")).isZero();
        assertThat(columnCount("settlement_policy_version", "active_marker")).isZero();
    }

    @Test
    void v12KeepsExistingRunsAndFilesAndSeedsScheduleState() {
        flyway().target("11").load().migrate();
        insertRun("FAILED");
        insertRun("SUCCEEDED");
        insertFile("TRANSACTIONS", "a", "LOADED", "FINAL");
        insertFile("TRANSACTIONS", "b", "REJECTED", null);

        flyway().target("12").load().migrate();

        assertThat(jdbc.queryForList("SELECT status, failure_code, failure_detail FROM settlement_job_run"
                + " ORDER BY id"))
                .extracting(row -> row.get("status"), row -> row.get("failure_code"),
                        row -> row.get("failure_detail"))
                .containsExactly(tuple("FAILED", null, null), tuple("SUCCEEDED", null, null));
        assertThat(jdbc.queryForList("SELECT status, downloaded_at FROM import_file ORDER BY id"))
                .extracting(row -> row.get("status"), row -> row.get("downloaded_at"))
                .containsExactly(tuple("LOADED", null), tuple("REJECTED", null));
        assertThat(jdbc.queryForList("SELECT * FROM settlement_schedule_state")).singleElement()
                .satisfies(row -> {
                    assertThat(((Number) row.get("id")).intValue()).isEqualTo(1);
                    assertThat(((Number) row.get("resume_attempts")).intValue()).isZero();
                    assertThat(row.get("lease_owner")).isNull();
                    assertThat(row.get("lease_until")).isNull();
                    assertThat(row.get("resume_settlement_run_id")).isNull();
                    assertThat(row.get("resume_next_at")).isNull();
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_schedule_day", Long.class)).isZero();
    }

    private void insertRun(String status) {
        jdbc.update("INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until,"
                + " triggered_by, reason, started_at, finished_at) VALUES ('RECONCILE', '2026-12-16', '*', ?,"
                + " '2026-12-17 00:10:00', 'op', '대사', '2026-12-17 00:00:00', '2026-12-17 00:01:00')", status);
    }

    /** V10 뒤의 스키마용. REJECTED가 아닌 파일은 최종본 표시가 있어야 한다. */
    private void insertFile(String type, String hash, String status, String completeness) {
        jdbc.update("INSERT INTO import_file (source_type, source, business_date, content_hash, content,"
                + " row_count, inserted_count, duplicate_count, conflict_count, status, completeness, imported_by,"
                + " created_at) VALUES (?, 'A', '2026-12-16', ?, '', 0, 0, 0, 0, ?, ?, 'op',"
                + " '2026-12-17 00:00:00')", type, hash.repeat(64), status, completeness);
    }

    private FluentConfiguration flyway() {
        return Flyway.configure().dataSource(dataSource).defaultSchema(SCHEMA).locations("classpath:db/migration");
    }

    private void insertFile(String type, String hash, String status) {
        jdbc.update("INSERT INTO import_file (source_type, source, business_date, content_hash, content,"
                + " row_count, inserted_count, duplicate_count, conflict_count, status, imported_by, created_at)"
                + " VALUES (?, 'A', '2026-12-16', ?, '', 0, 0, 0, 0, ?, 'op', '2026-12-17 00:00:00')",
                type, hash.repeat(64), status);
    }

    private long columnCount(String table, String column) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns"
                + " WHERE table_schema = ? AND table_name = ? AND column_name = ?", Long.class, SCHEMA, table, column);
    }

    private long tableCount(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema = ? AND table_name = ?", Long.class, SCHEMA, table);
    }
}
