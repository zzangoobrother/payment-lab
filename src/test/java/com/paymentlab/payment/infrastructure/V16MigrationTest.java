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

/** 공유 MySQL 컨테이너에 새 데이터베이스를 만들어 V15까지 적용하고 행을 넣은 뒤 V16을 적용한다(O-18). */
class V16MigrationTest extends IntegrationTest {

    private static final String USER = "root";
    private static final String AT = "'2026-12-30 00:00:00.000000'";

    private static String baseUrl() {
        return MYSQL.getJdbcUrl().replaceFirst("/[^/?]*(\\?.*)?$", "/");
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure().dataSource(url, USER, MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    private static List<String> rows(Statement st, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> values = new ArrayList<>();
                for (int i = 1; i <= columns; i++) {
                    values.add(rs.getString(i));
                }
                rows.add(String.join("|", values));
            }
        }
        return rows;
    }

    @Test
    void existingRowsAreKeptAndNoEventIsCreated() throws Exception {
        String db = "v16_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = MYSQL.getPassword();
        try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl() + db;
            flyway(url, "15").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                st.execute("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, card_group,"
                        + " status, version, created_at, updated_at) VALUES (1, 'o-1', 'ONLINE', 1, 300, 'KRW',"
                        + " 'GENERAL', 'PAID', 3, " + AT + ", " + AT + ")");
                st.execute("INSERT INTO orders (id, order_ref, channel, member_id, amount, coupon_discount,"
                        + " active_payment_id, created_at) VALUES (1, 'o-1', 'ONLINE', 1, 300, 0, 1, " + AT + ")");
                st.execute("INSERT INTO payment_cancel (id, payment_id, card_amount, point_amount, status,"
                        + " created_at, completed_at) VALUES (1, 1, 100, 0, 'COMPLETED', " + AT + ", " + AT + ")");
                List<String> orders = rows(st, "SELECT * FROM orders");
                List<String> payments = rows(st, "SELECT * FROM payment");
                List<String> cancels = rows(st, "SELECT * FROM payment_cancel");

                flyway(url, "16").migrate();

                // 새 열은 표의 끝에 붙고 NULL이다. 앞의 값은 그대로다
                assertThat(rows(st, "SELECT * FROM orders")).containsExactly(orders.getFirst() + "|null");
                assertThat(rows(st, "SELECT * FROM payment")).containsExactly(payments.getFirst() + "|null");
                assertThat(rows(st, "SELECT registration_id FROM orders")).containsExactly("null");
                assertThat(rows(st, "SELECT order_registration_id FROM payment")).containsExactly("null");
                assertThat(rows(st, "SELECT * FROM payment_cancel")).isEqualTo(cancels);
                assertThat(rows(st, "SELECT COUNT(*) FROM outbox_event")).containsExactly("0");
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                    Statement st = admin.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db);
            }
        }
    }
}
