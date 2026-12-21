package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.paymentlab.support.IntegrationTest.mockDbConnection;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class RoutingSchemaTest extends IntegrationTest {

    private static final String SEED_VERSION = "2026-12-20.1";

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    PaymentLegRepository legRepository;
    @Autowired
    PaymentAttemptRepository attemptRepository;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void seedPolicyIsActiveWithDefaultAndPremiumRules() {
        List<Map<String, Object>> rules = jdbc.queryForList(
                "SELECT card_group, channel, provider, priority FROM route_policy_rule WHERE version = ?"
                        + " ORDER BY card_group, priority", SEED_VERSION);
        assertThat(rules).hasSize(4);
        assertThat(rules).extracting(r -> r.get("card_group") + "/" + r.get("channel") + "/" + r.get("provider")
                + "/" + r.get("priority")).containsExactly(
                        "*/*/A/1", "*/*/B/2", "PREMIUM/*/B/1", "PREMIUM/*/A/2");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM route_policy_version WHERE active", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT version FROM route_policy_version WHERE active", String.class))
                .isEqualTo(SEED_VERSION);
    }

    @Test
    void secondActiveVersionIsRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO route_policy_version (version, active, created_at) VALUES ('dup-active', TRUE, NOW(6))"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void notSentWithoutReasonIsRejected() {
        long attemptId = savedAttemptId();
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE payment_attempt SET status = 'NOT_SENT', not_sent_reason = NULL WHERE id = ?", attemptId))
                .isInstanceOfAny(DataIntegrityViolationException.class, UncategorizedSQLException.class);
        jdbc.update("UPDATE payment_attempt SET status = 'NOT_SENT', not_sent_reason = 'CONNECT_FAILED' WHERE id = ?",
                attemptId);
    }

    @Test
    void switchingActiveVersionInOneTransactionSucceeds() {
        jdbc.update("INSERT INTO route_policy_version (version, active, created_at) VALUES ('switch-test', FALSE, NOW(6))");
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("UPDATE route_policy_version SET active = FALSE WHERE active");
                jdbc.update("UPDATE route_policy_version SET active = TRUE WHERE version = 'switch-test'");
            });
            assertThat(jdbc.queryForObject("SELECT version FROM route_policy_version WHERE active", String.class))
                    .isEqualTo("switch-test");
        } finally {
            // 정책 테이블은 테스트마다 비우지 않으므로 시드 상태로 되돌린다
            jdbc.update("UPDATE route_policy_version SET active = FALSE WHERE active");
            jdbc.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", SEED_VERSION);
            jdbc.update("DELETE FROM route_policy_version WHERE version = 'switch-test'");
        }
    }

    @Test
    void explicitCardGroupIsStored() {
        Payment payment = paymentRepository.save(Payment.start("O-CG", Channel.ONLINE, 1L, Money.won(1000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1000))), "PREMIUM", Instant.now()));
        assertThat(jdbc.queryForObject("SELECT card_group FROM payment WHERE id = ?", String.class, payment.id()))
                .isEqualTo("PREMIUM");
    }

    @Test
    void omittedCardGroupDefaultsToGeneral() {
        jdbc.update("INSERT INTO payment (order_ref, channel, member_id, amount, currency, status, version,"
                + " created_at, updated_at) VALUES ('O-DEF', 'ONLINE', 1, 1000, 'KRW', 'PROCESSING', 0,"
                + " NOW(6), NOW(6))");
        assertThat(jdbc.queryForObject("SELECT card_group FROM payment WHERE order_ref = 'O-DEF'", String.class))
                .isEqualTo("GENERAL");
    }

    @Test
    void v5MigrationBackfillsExistingRows() throws Exception {
        String db = "v5_migration_check";
        try (Connection admin = mockDbConnection("mysql"); Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + db);
            st.execute("CREATE DATABASE " + db);
        }
        try {
            String url = MYSQL.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + db + "$1");
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword())
                    .locations("classpath:db/migration").target("4").load().migrate();
            try (Connection c = mockDbConnection(db); Statement st = c.createStatement()) {
                st.execute("INSERT INTO payment (order_ref, channel, member_id, amount, currency, status, version,"
                        + " created_at, updated_at) VALUES ('O-OLD', 'ONLINE', 1, 1000, 'KRW', 'FAILED', 0,"
                        + " NOW(6), NOW(6))");
                st.execute("INSERT INTO payment_leg (payment_id, method, amount, status, version)"
                        + " SELECT id, 'CARD', 1000, 'FAILED', 0 FROM payment");
                st.execute("INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,"
                        + " amount, status, version, created_at, updated_at)"
                        + " SELECT id, 'AUTHORIZE', 1, 'A', 'old-auth', 1000, 'NOT_SENT', 0, NOW(6), NOW(6)"
                        + " FROM payment_leg");
                st.execute("INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,"
                        + " amount, status, version, created_at, updated_at)"
                        + " SELECT id, 'CANCEL', 1, 'A', 'old-cancel', 1000, 'NOT_SENT', 0, NOW(6), NOW(6)"
                        + " FROM payment_leg");
            }
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword())
                    .locations("classpath:db/migration").load().migrate();
            try (Connection c = mockDbConnection(db); Statement st = c.createStatement()) {
                ResultSet rs = st.executeQuery("SELECT card_group FROM payment");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("GENERAL");
                rs = st.executeQuery("SELECT route_policy_version, not_sent_reason FROM payment_attempt");
                int rows = 0;
                while (rs.next()) {
                    rows++;
                    assertThat(rs.getString(1)).isNull();
                    assertThat(rs.getString(2)).isEqualTo("CONFIRMED_NOT_PROCESSED");
                }
                assertThat(rows).isEqualTo(2);
            }
        } finally {
            try (Connection admin = mockDbConnection("mysql"); Statement st = admin.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + db);
            }
        }
    }

    private long savedAttemptId() {
        Payment payment = paymentRepository.save(Payment.start("O-RS", Channel.ONLINE, 1L, Money.won(1000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1000))), "GENERAL", Instant.now()));
        PaymentLeg leg = legRepository.save(PaymentLeg.start(payment.id(), PaymentMethod.CARD, Money.won(1000)));
        return attemptRepository.save(PaymentAttempt.authorizeSending(leg.id(), 1, "A", "rs-req",
                Money.won(1000), SEED_VERSION, Instant.now())).id();
    }
}
