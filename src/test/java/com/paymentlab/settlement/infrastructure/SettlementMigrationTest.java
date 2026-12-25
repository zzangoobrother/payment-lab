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

/** 공용 MySQL에 별도 스키마를 만들어, 4a 데이터가 있는 상태에서 V10을 올려 본다(설계 5.3). */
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

        assertThatThrownBy(() -> flyway().load().migrate()).isInstanceOf(FlywayException.class)
                .hasMessageContaining("chk_import_file_v10_no_loading");

        assertThat(columnCount("import_file", "completeness")).isZero();
        assertThat(columnCount("acquisition_record", "payout_group_id")).isZero();
        assertThat(tableCount("payout_record")).isZero();

        // 4a 버전에서 파일을 끝낸 상태를 만들고 다시 올린다
        jdbc.update("UPDATE import_file SET status = 'LOADED'");
        flyway().load().repair();
        flyway().load().migrate();

        assertThat(jdbc.queryForObject("SELECT completeness FROM import_file", String.class)).isEqualTo("FINAL");
    }

    @Test
    void v10FillsCompletenessOfExistingFiles() {
        insertFile("TRANSACTIONS", "a", "LOADED");
        insertFile("ACQUISITIONS", "b", "LOADED");
        insertFile("TRANSACTIONS", "c", "REJECTED");
        insertFile("ACQUISITIONS", "d", "REJECTED");

        flyway().load().migrate();

        assertThat(jdbc.queryForList("SELECT completeness FROM import_file ORDER BY id", String.class))
                .containsExactly("FINAL", "PARTIAL", null, null);
    }

    @Test
    void v10SeedsOneActivePolicyWithBothProviders() {
        flyway().load().migrate();

        assertThat(jdbc.queryForList("SELECT version FROM settlement_policy_version WHERE active", String.class))
                .containsExactly("1");
        assertThat(jdbc.queryForList("SELECT provider, fee_rate FROM settlement_fee_rule WHERE version = '1'"
                + " ORDER BY provider"))
                .extracting(row -> row.get("provider"), row -> row.get("fee_rate"))
                .containsExactly(tuple("A", new BigDecimal("0.015000")), tuple("B", new BigDecimal("0.015000")));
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
