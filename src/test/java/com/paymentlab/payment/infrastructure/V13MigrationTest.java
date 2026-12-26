package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.support.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** 공유 MySQL 컨테이너에 새 데이터베이스를 만들어 V12까지 적용한 뒤 V13까지만 적용해 기존 멱등 행의 이동을 검증한다. */
class V13MigrationTest extends IntegrationTest {

    private static final String USER = "root";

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

    /** 새 DB를 만들고 V12까지 적용한 상태에서 before를 실행하고, V13까지 적용한 뒤 after를 실행한다. */
    private void withMigratedDb(DbBody before, DbBody after) throws Exception {
        String db = "v13_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = MYSQL.getPassword();
        try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl() + db;
            flyway(url, "12").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                before.run(c, st);
            }
            flyway(url, "13").migrate();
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

    private static void insertPayment(Statement st, long id, String channel, long memberId) throws SQLException {
        st.execute("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version,"
                + " created_at, updated_at) VALUES (" + id + ", 'o-" + id + "', '" + channel + "', " + memberId
                + ", 300, 'KRW', 'PAID', 0, '2026-12-26 00:00:00.000000', '2026-12-26 00:00:00.000000')");
    }

    private static void insertIdempotencyRow(Statement st, String scope, String operation, long paymentId)
            throws SQLException {
        st.execute("INSERT INTO idempotency_request (client_scope, operation, idem_key, payload_hash, payment_id,"
                + " created_at) VALUES ('" + scope + "', '" + operation + "', 'k-" + paymentId + "', REPEAT('"
                + paymentId + "', 64), " + paymentId + ", '2026-12-26 00:00:00.000000')");
    }

    private static List<String> rows(Statement st) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT client_scope, operation, payment_id, idem_key, payload_hash"
                + " FROM idempotency_request ORDER BY payment_id, operation DESC")) {
            while (rs.next()) {
                rows.add(String.join("|", rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)));
            }
        }
        return rows;
    }

    private static String row(String scope, String operation, long paymentId) {
        return String.join("|", scope, operation, String.valueOf(paymentId), "k-" + paymentId,
                String.valueOf(paymentId).repeat(64));
    }

    @Test
    void v13MovesOnlineRowsToMemberScope() throws Exception {
        withMigratedDb((c, st) -> {
            insertPayment(st, 1, "ONLINE", 1);
            insertPayment(st, 2, "ONLINE", 2);
            insertPayment(st, 3, "POS", 1);
            for (String operation : List.of("CREATE_PAYMENT", "CANCEL_PAYMENT")) {
                insertIdempotencyRow(st, "ONLINE", operation, 1);
                insertIdempotencyRow(st, "ONLINE", operation, 2);
                insertIdempotencyRow(st, "POS", operation, 3);
            }
        }, (c, st) -> assertThat(rows(st)).containsExactly(
                row("ONLINE:1", "CREATE_PAYMENT", 1), row("ONLINE:1", "CANCEL_PAYMENT", 1),
                row("ONLINE:2", "CREATE_PAYMENT", 2), row("ONLINE:2", "CANCEL_PAYMENT", 2),
                row("POS", "CREATE_PAYMENT", 3), row("POS", "CANCEL_PAYMENT", 3)));
    }
}
