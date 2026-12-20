package com.paymentlab.recovery.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.support.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** 공유 MySQL 컨테이너에 새 데이터베이스를 만들어 V3까지 적용한 뒤 V4까지만 적용해 V4 스키마를 검증한다(이후 버전의 영향을 받지 않는다). */
class V4MigrationTest extends IntegrationTest {

    private static final int MYSQL_ER_DUP_ENTRY = 1062;
    private static final int MYSQL_ER_CHECK_CONSTRAINT_VIOLATED = 3819;

    private static String baseUrl() {
        return MYSQL.getJdbcUrl().replaceFirst("/[^/?]*(\\?.*)?$", "/");
    }

    private static final String USER = "root";

    @FunctionalInterface
    private interface DbBody {
        void run(Connection c, Statement st) throws Exception;
    }

    private static Flyway flyway(String url, String target) {
        var config = Flyway.configure().dataSource(url, USER, MYSQL.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            config.target(target);
        }
        return config.load();
    }

    /** 새 DB를 만들고 V3까지 적용한 상태에서 before를 실행하고, V4까지 적용한 뒤 after를 실행한다. */
    private void withMigratedDb(DbBody before, DbBody after) throws Exception {
        String db = "v4_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = MYSQL.getPassword();
        try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl() + db;
            flyway(url, "3").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                before.run(c, st);
            }
            flyway(url, "4").migrate();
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

    private static void insertPaymentAndLeg(Statement st) throws SQLException {
        st.execute("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version,"
                + " created_at, updated_at) VALUES (1, 'o-1', 'APP', 1, 300, 'KRW', 'PAID', 0,"
                + " '2026-12-14 00:00:00.000000', '2026-12-14 00:00:00.000000')");
        st.execute("INSERT INTO payment_leg (id, payment_id, method, amount, status, version)"
                + " VALUES (1, 1, 'CARD', 300, 'APPROVED', 0)");
        st.execute("INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider,"
                + " merchant_request_id, ext_tx_id, amount, status, lease_until, next_check_at, version,"
                + " created_at, updated_at) VALUES"
                + " (10, 1, 'AUTHORIZE', 1, 'A', 'mr-10', 'tx-10', 300, 'SUCCEEDED', NULL, NULL, 0,"
                + "  '2026-12-14 00:00:00.000000', '2026-12-14 00:00:00.000000')");
    }

    private static void insertTask(Statement st, long id, String state, String parkedAtSql) throws SQLException {
        st.execute("INSERT INTO recovery_task (id, attempt_id, task_type, state, retry_count, next_run_at, version,"
                + " created_at, updated_at, parked_at) VALUES (" + id + ", 10, 'T" + id + "', '" + state
                + "', 0, '2026-12-14 00:00:00.000000', 0, '2026-12-14 00:00:00.000000',"
                + " '2026-12-14 00:00:00.000000', " + parkedAtSql + ")");
    }

    @Test
    void v4AddsColumnsWithDefaults() throws Exception {
        withMigratedDb((c, st) -> {
            insertPaymentAndLeg(st);
            st.execute("INSERT INTO recovery_task (id, attempt_id, task_type, state, retry_count, next_run_at,"
                    + " version, created_at, updated_at) VALUES (1, 10, 'INQUIRE_AUTHORIZATION', 'PENDING', 2,"
                    + " '2026-12-14 00:00:00.000000', 0, '2026-12-14 00:00:00.000000', '2026-12-14 00:00:00.000000')");
        }, (c, st) -> {
            try (ResultSet rs = st.executeQuery(
                    "SELECT apply_failure_count, last_failure, parked_at, retry_count, state FROM recovery_task")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
                assertThat(rs.getString(2)).isNull();
                assertThat(rs.getTimestamp(3)).isNull();
                assertThat(rs.getInt(4)).isEqualTo(2);
                assertThat(rs.getString(5)).isEqualTo("PENDING");
                assertThat(rs.next()).isFalse();
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ops_audit_log")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            st.execute("INSERT INTO ops_audit_log (operator_id, action, target_type, target_id, before_state,"
                    + " after_state, created_at) VALUES ('op-1', 'RETRY', 'RECOVERY_TASK', 1, 'PARKED', 'PENDING',"
                    + " '2026-12-14 00:00:00.000000')");
            try (ResultSet rs = st.executeQuery("SELECT id FROM ops_audit_log")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isPositive();
            }
        });
    }

    @Test
    void entryLegActionIsUnique() throws Exception {
        withMigratedDb((c, st) -> insertPaymentAndLeg(st), (c, st) -> {
            String insert = "INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)"
                    + " VALUES (1, 10, 'CANCEL', 300, '%s', '2026-12-14 00:00:00.000000')";
            st.execute(String.format(insert, "CANCEL:A:cx-1"));
            assertThatThrownBy(() -> st.execute(String.format(insert, "CANCEL:A:cx-2")))
                    .isInstanceOfSatisfying(SQLException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(MYSQL_ER_DUP_ENTRY);
                        assertThat(e.getMessage()).contains("uk_payment_entry_leg_action");
                    });
            // 같은 Leg라도 action이 다르면 들어간다
            st.execute("INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)"
                    + " VALUES (1, 10, 'AUTHORIZE', 300, 'A:tx-10', '2026-12-14 00:00:00.000000')");
        });
    }

    @Test
    void parkedRequiresParkedAt() throws Exception {
        withMigratedDb((c, st) -> insertPaymentAndLeg(st), (c, st) -> {
            assertThatThrownBy(() -> insertTask(st, 1, "PARKED", "NULL"))
                    .isInstanceOfSatisfying(SQLException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(MYSQL_ER_CHECK_CONSTRAINT_VIOLATED);
                        assertThat(e.getMessage()).contains("chk_recovery_task_parked");
                    });
            insertTask(st, 2, "PARKED", "'2026-12-14 00:00:00.000000'");
            insertTask(st, 3, "PENDING", "NULL");
        });
    }
}
