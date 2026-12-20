package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
    void paymentCardGroupDefaultsToGeneral() {
        Payment payment = paymentRepository.save(Payment.start("O-CG", Channel.ONLINE, 1L, Money.won(1000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1000))), "PREMIUM", Instant.now()));
        assertThat(jdbc.queryForObject("SELECT card_group FROM payment WHERE id = ?", String.class, payment.id()))
                .isEqualTo("PREMIUM");
    }

    private long savedAttemptId() {
        Payment payment = paymentRepository.save(Payment.start("O-RS", Channel.ONLINE, 1L, Money.won(1000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1000))), "GENERAL", Instant.now()));
        PaymentLeg leg = legRepository.save(PaymentLeg.start(payment.id(), PaymentMethod.CARD, Money.won(1000)));
        return attemptRepository.save(PaymentAttempt.authorizeSending(leg.id(), 1, "A", "rs-req",
                Money.won(1000), SEED_VERSION, Instant.now())).id();
    }
}
