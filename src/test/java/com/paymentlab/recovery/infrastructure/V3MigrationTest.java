package com.paymentlab.recovery.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** 공유 MySQL 컨테이너에 새 데이터베이스를 만들어 V2까지 적용한 뒤 V3 보정을 검증한다. */
class V3MigrationTest extends IntegrationTest {

    @Test
    void v3BackfillsTasksForUnresolvedLegacyAttempts() throws Exception {
        String db = "v3_migration_" + UUID.randomUUID().toString().replace("-", "");
        String baseUrl = MYSQL.getJdbcUrl().replaceFirst("/[^/?]*(\\?.*)?$", "/");
        String user = "root";
        String password = MYSQL.getPassword();

        try (Connection admin = DriverManager.getConnection(baseUrl, user, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl + db;
            Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration")
                    .target("2").load().migrate();

            try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement()) {
                st.execute("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version,"
                        + " created_at, updated_at) VALUES (1, 'o-1', 'APP', 1, 300, 'KRW', 'UNKNOWN', 0,"
                        + " '2026-12-14 00:00:00.000000', '2026-12-14 00:00:00.000000')");
                st.execute("INSERT INTO payment_leg (id, payment_id, method, amount, status, version)"
                        + " VALUES (1, 1, 'CARD', 300, 'UNKNOWN', 0)");
                // 10: SENDING(lease), 11: UNKNOWN(next_check_at 있음), 12: SUCCEEDED(보정 대상 아님)
                st.execute("INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider,"
                        + " merchant_request_id, ext_tx_id, amount, status, lease_until, next_check_at, version,"
                        + " created_at, updated_at) VALUES"
                        + " (10, 1, 'AUTHORIZE', 1, 'A', 'mr-10', NULL, 100, 'SENDING',"
                        + "  '2026-12-14 00:00:10.000000', NULL, 0, '2026-12-14 00:00:00.000000', '2026-12-14 00:00:00.000000'),"
                        + " (11, 1, 'AUTHORIZE', 2, 'A', 'mr-11', NULL, 100, 'UNKNOWN',"
                        + "  NULL, '2026-12-14 00:05:00.000000', 0, '2026-12-14 00:01:00.000000', '2026-12-14 00:01:00.000000'),"
                        + " (12, 1, 'AUTHORIZE', 3, 'A', 'mr-12', 'tx-12', 100, 'SUCCEEDED',"
                        + "  NULL, NULL, 0, '2026-12-14 00:02:00.000000', '2026-12-14 00:02:00.000000')");
            }

            Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration")
                    .load().migrate();

            try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT attempt_id, task_type, state, retry_count, version,"
                        + " DATE_FORMAT(next_run_at, '%Y-%m-%d %H:%i:%s.%f') FROM recovery_task ORDER BY attempt_id")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(10L);
                    assertThat(rs.getString(2)).isEqualTo("INQUIRE_AUTHORIZATION");
                    assertThat(rs.getString(3)).isEqualTo("PENDING");
                    assertThat(rs.getInt(4)).isZero();
                    assertThat(rs.getLong(5)).isZero();
                    assertThat(rs.getString(6)).isEqualTo("2026-12-14 00:00:10.000000"); // lease_until
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(11L);
                    assertThat(rs.getString(2)).isEqualTo("INQUIRE_AUTHORIZATION");
                    assertThat(rs.getString(3)).isEqualTo("PENDING");
                    assertThat(rs.getInt(4)).isZero();
                    assertThat(rs.getLong(5)).isZero();
                    assertThat(rs.getString(6)).isEqualTo("2026-12-14 00:05:00.000000"); // next_check_at
                    assertThat(rs.next()).isFalse();
                }
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(gateway_contract = 'LEGACY')"
                        + " FROM payment_attempt")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isEqualTo(3);
                    assertThat(rs.getInt(2)).isEqualTo(3);
                }
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(baseUrl, user, password);
                    Statement st = admin.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db);
            }
        }
    }
}
