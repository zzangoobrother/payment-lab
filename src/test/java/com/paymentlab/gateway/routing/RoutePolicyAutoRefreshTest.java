package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.recovery.worker.RecoveryScheduler;
import com.paymentlab.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

// 200ms 갱신 컨텍스트가 이후 테스트에 남아 로그 잡음을 만들지 않게 한다
@DirtiesContext
@TestPropertySource(properties = {"payment.recovery.enabled=false", "payment.routing.refresh-interval=200ms"})
class RoutePolicyAutoRefreshTest extends IntegrationTest {

    private static final String SEED_VERSION = "2026-12-20.1";
    private static final String TEST_VERSION = "auto-v";

    @Autowired
    RoutePolicyCache cache;

    @Autowired
    ApplicationContext context;

    @Autowired
    TransactionTemplate transactionTemplate;

    @AfterEach
    void restoreSeed() {
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version <> ?", SEED_VERSION);
        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ?", TEST_VERSION);
        jdbcTemplate.update("DELETE FROM route_policy_version WHERE version = ?", TEST_VERSION);
        cache.reload();
    }

    @Test
    void policyRefreshesAutomaticallyEvenWithRecoveryDisabled() throws InterruptedException {
        assertThat(context.getBeanNamesForType(RecoveryScheduler.class)).isEmpty();

        transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("INSERT INTO route_policy_version (version, active, created_at) VALUES (?, FALSE, NOW(6))", TEST_VERSION);
            jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES (?, '*', '*', 'B', 1)", TEST_VERSION);
            jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version = ?", SEED_VERSION);
            jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", TEST_VERSION);
        });

        Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
        while (!TEST_VERSION.equals(cache.current().version()) && Instant.now().isBefore(deadline)) {
            Thread.sleep(50);
        }

        assertThat(cache.current().version()).isEqualTo(TEST_VERSION);
    }
}
