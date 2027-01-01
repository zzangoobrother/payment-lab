package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

/** 공유 MySQL 컨테이너에 새 데이터베이스를 만들어 V14까지 적용한 뒤 V15까지만 적용해 전환을 검증한다. */
class V15MigrationTest extends IntegrationTest {

    private static final String USER = "root";
    private static final int MYSQL_ER_DUP_ENTRY = 1062;
    private static final String AT = "'2026-12-30 00:00:00.000000'";

    private static String baseUrl() {
        return MYSQL.getJdbcUrl().replaceFirst("/[^/?]*(\\?.*)?$", "/");
    }

    @FunctionalInterface
    private interface DbBody {
        void run(String url, Statement st) throws Exception;
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure().dataSource(url, USER, MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    /** 새 DB를 만들고 V14까지 적용한 상태에서 body를 실행한다. */
    private void withV14Db(DbBody body) throws Exception {
        String db = "v15_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = MYSQL.getPassword();
        try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                Statement st = admin.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = baseUrl() + db;
            flyway(url, "14").migrate();
            try (Connection c = DriverManager.getConnection(url, USER, password); Statement st = c.createStatement()) {
                body.run(url, st);
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(baseUrl(), USER, password);
                    Statement st = admin.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db);
            }
        }
    }

    private static void insertPayment(Statement st, long id, String status) throws SQLException {
        st.execute("INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version,"
                + " created_at, updated_at) VALUES (" + id + ", 'o-" + id + "', 'ONLINE', 1, 300, 'KRW', '" + status
                + "', 0, " + AT + ", " + AT + ")");
    }

    private static void insertLeg(Statement st, long id, long paymentId, String method, long amount, String status)
            throws SQLException {
        st.execute("INSERT INTO payment_leg (id, payment_id, method, amount, status, version) VALUES (" + id + ", "
                + paymentId + ", '" + method + "', " + amount + ", '" + status + "', 0)");
    }

    private static void insertReservation(Statement st, long id, long legId, String status, long lotId,
            long amount) throws SQLException {
        st.execute("INSERT INTO point_reservation (id, leg_id, member_id, amount, status, expires_at, version,"
                + " created_at, updated_at) VALUES (" + id + ", " + legId + ", 1, " + amount + ", '" + status + "', "
                + AT + ", 0, " + AT + ", " + AT + ")");
        st.execute("INSERT INTO point_reservation_lot (id, reservation_id, lot_id, amount) VALUES (" + id + ", " + id
                + ", " + lotId + ", " + amount + ")");
    }

    private static void insertPointLot(Statement st, long id) throws SQLException {
        st.execute("INSERT INTO point_lot (id, member_id, earn_ref, earned_amount, remaining, reserved, expires_at,"
                + " created_at) VALUES (" + id + ", 1, 'earn-" + id + "', 1000, 1000, 0, " + AT + ", " + AT + ")");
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

    /** V15가 만들었는지 볼 수 있는 표와 열의 수. */
    private static List<String> v15Objects(Statement st) throws SQLException {
        return rows(st, "SELECT (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'payment_leg' AND column_name = 'canceled_amount'),"
                + " (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()"
                + " AND table_name = 'payment_cancel')");
    }

    @Test
    void cancelingPaymentBlocksMigration() throws Exception {
        withV14Db((url, st) -> {
            insertPayment(st, 1, "CANCELING");

            assertThatThrownBy(() -> flyway(url, "15").migrate())
                    .hasMessageContaining("chk_payment_v15_no_canceling");
            assertThat(v15Objects(st)).containsExactly("0|0");

            st.execute("UPDATE payment SET status = 'CANCELED' WHERE id = 1");
            flyway(url, "15").repair();
            flyway(url, "15").migrate();

            assertThat(v15Objects(st)).containsExactly("1|1");
        });
    }

    @Test
    void recoveringPaymentDoesNotBlock() throws Exception {
        withV14Db((url, st) -> {
            insertPayment(st, 1, "RECOVERING");

            flyway(url, "15").migrate();

            assertThat(v15Objects(st)).containsExactly("1|1");
        });
    }

    @Test
    void canceledLegsAreBackfilled() throws Exception {
        withV14Db((url, st) -> {
            // 고객 취소(결제 CANCELED), 보상 취소(결제 FAILED), 승인만 된 결제
            insertPayment(st, 1, "CANCELED");
            insertPayment(st, 2, "FAILED");
            insertPayment(st, 3, "PAID");
            insertLeg(st, 1, 1, "CARD", 300, "CANCELED");
            insertLeg(st, 2, 2, "CARD", 300, "CANCELED");
            insertLeg(st, 3, 3, "CARD", 300, "APPROVED");

            flyway(url, "15").migrate();

            assertThat(rows(st, "SELECT id, canceled_amount FROM payment_leg ORDER BY id"))
                    .containsExactly("1|300", "2|300", "3|0");
        });
    }

    @Test
    void restoredReservationsAreBackfilled() throws Exception {
        withV14Db((url, st) -> {
            insertPayment(st, 1, "CANCELED");
            insertPayment(st, 2, "PAID");
            insertLeg(st, 1, 1, "POINT", 300, "CANCELED");
            insertLeg(st, 2, 2, "POINT", 300, "APPROVED");
            insertPointLot(st, 1);
            insertReservation(st, 1, 1, "RESTORED", 1, 300);
            insertReservation(st, 2, 2, "CONFIRMED", 1, 300);

            flyway(url, "15").migrate();

            assertThat(rows(st, "SELECT id, restored_amount FROM point_reservation_lot ORDER BY id"))
                    .containsExactly("1|300", "2|0");
        });
    }

    @Test
    void existingEntriesKeepUniqueness() throws Exception {
        withV14Db((url, st) -> {
            insertPayment(st, 1, "CANCELED");
            insertLeg(st, 1, 1, "CARD", 300, "CANCELED");
            String insert = "INSERT INTO payment_entry (leg_id, action, amount, source_ref, created_at)"
                    + " VALUES (1, 'CANCEL', 300, '%s', " + AT + ")";
            st.execute(insert.formatted("CANCEL:A:cx-1"));

            flyway(url, "15").migrate();

            assertThat(rows(st, "SELECT cancel_id, cancel_key FROM payment_entry")).containsExactly("null|0");
            assertThatThrownBy(() -> st.execute(insert.formatted("CANCEL:A:cx-2")))
                    .isInstanceOfSatisfying(SQLException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(MYSQL_ER_DUP_ENTRY);
                        assertThat(e.getMessage()).contains("uk_payment_entry_leg_action_cancel");
                    });
        });
    }
}
