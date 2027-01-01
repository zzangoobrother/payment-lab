package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 공용 컨테이너에 별도 스키마를 만들어, 기존 데이터가 있는 상태의 마이그레이션을 확인한다. */
class MockMigrationTest extends MockDatabaseTest {

    private static final String SCHEMA = "mig_v4";

    @Test
    void v4AssignsGroupsToExistingAcquiredRows() throws Exception {
        try (Connection connection = adminConnection()) {
            SingleConnectionDataSource dataSource = new SingleConnectionDataSource(connection, true);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("DROP DATABASE IF EXISTS " + SCHEMA);
            flyway(dataSource).target("3").load().migrate();
            insert(jdbc, "a1", "M001", "2026-12-18", "ACQUIRED");
            insert(jdbc, "a2", "M001", "2026-12-18", "ACQUIRED");
            insert(jdbc, "a3", "M001", "2026-12-19", "ACQUIRED");
            insert(jdbc, "a4", "m001", "2026-12-18", "ACQUIRED");
            insert(jdbc, "r1", "M001", "2026-12-18", "REJECTED");
            insert(jdbc, "n1", "M001", "2026-12-18", "NONE");

            flyway(dataSource).load().migrate();

            String first = groupOf(jdbc, "a1");
            assertThat(first).startsWith("MIG-PG-");
            assertThat(groupOf(jdbc, "a2")).isEqualTo(first);
            assertThat(groupOf(jdbc, "a3")).startsWith("MIG-PG-").isNotEqualTo(first);
            // 대소문자만 다른 가맹점은 다른 그룹이다
            assertThat(groupOf(jdbc, "a4")).startsWith("MIG-PG-").isNotEqualTo(first);
            assertThat(groupOf(jdbc, "r1")).isNull();
            assertThat(groupOf(jdbc, "n1")).isNull();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + SCHEMA
                    + ".mock_payout_group WHERE closed_at IS NULL", Long.class)).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + SCHEMA
                    + ".mock_settlement_close WHERE id = 1 AND closed_through IS NULL", Long.class)).isEqualTo(1);
            jdbc.execute("DROP DATABASE " + SCHEMA);
        }
    }

    @Test
    void v5AllowsSeveralCanceledRowsPerOriginal() throws Exception {
        try (Connection connection = adminConnection()) {
            SingleConnectionDataSource dataSource = new SingleConnectionDataSource(connection, true);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("DROP DATABASE IF EXISTS " + SCHEMA);
            flyway(dataSource).target("4").load().migrate();
            insertCanceled(jdbc, "c1");

            flyway(dataSource).load().migrate();

            insertCanceled(jdbc, "c2");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + SCHEMA
                    + ".mock_cancellation WHERE original_ext_tx_id = 'ext' AND status = 'CANCELED'", Long.class))
                    .isEqualTo(2);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = ? AND table_name = 'mock_cancellation'
                      AND column_name = 'canceled_original_ext_tx_id'
                    """, Long.class, SCHEMA)).isZero();
            assertThat(jdbc.queryForList("""
                    SELECT DISTINCT index_name FROM information_schema.statistics
                    WHERE table_schema = ? AND table_name = 'mock_cancellation'
                    """, String.class, SCHEMA))
                    .containsExactlyInAnyOrder("PRIMARY", "idx_mock_cancellation_original");
            jdbc.execute("DROP DATABASE " + SCHEMA);
        }
    }

    private static void insertCanceled(JdbcTemplate jdbc, String cancelRequestId) {
        jdbc.update("INSERT INTO " + SCHEMA + """
                .mock_cancellation
                    (cancel_request_id, original_ext_tx_id, status, amount, cancel_ext_tx_id, requested_at,
                     created_at, updated_at)
                VALUES (?, 'ext', 'CANCELED', 100, ?, NOW(6), NOW(6), NOW(6))
                """, cancelRequestId, "x-" + cancelRequestId);
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(
            SingleConnectionDataSource dataSource) {
        return Flyway.configure().dataSource(dataSource).defaultSchema(SCHEMA)
                .locations("classpath:db/migration");
    }

    private static void insert(JdbcTemplate jdbc, String requestId, String merchantId, String date,
            String resultStatus) {
        jdbc.update("INSERT INTO " + SCHEMA + """
                .mock_acquisition
                    (request_id, kind, original_ext_tx_id, amount, merchant_id, requested_business_date, status,
                     acquisition_date, result_status, accepted_at)
                VALUES (?, 'PURCHASE', ?, 1000, ?, ?, 'ACCEPTED', ?, ?, '2026-12-18 00:00:00')
                """, requestId, "ext-" + requestId, merchantId, date, date, resultStatus);
    }

    private static String groupOf(JdbcTemplate jdbc, String requestId) {
        return jdbc.queryForObject("SELECT payout_group_id FROM " + SCHEMA
                + ".mock_acquisition WHERE request_id = ?", String.class, requestId);
    }
}
