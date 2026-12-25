package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** 연결 실패 분류를 끈 설정(connect-failure-as-not-sent=false)에서도 회로·Bulkhead 거절은 우회하는지 검증한다. */
@TestPropertySource(properties = "payment.gateway.connect-failure-as-not-sent=false")
class PaymentFailoverDisabledTest extends IntegrationTest {

    private static final String ORDER = "O-FD";

    @DynamicPropertySource
    static void deadProvider(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry);
    }

    @Autowired
    PaymentService paymentService;

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private PayOutcome pay() {
        testOrders.create(ORDER, Channel.ONLINE, 80_000);
        return paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-FD", ORDER, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve"));
    }

    private List<Map<String, Object>> attempts() {
        return jdbcTemplate.queryForList("SELECT * FROM payment_attempt ORDER BY attempt_no");
    }

    @Test
    void connectFailureIsUnknownAndNotFailedOverWhenDisabled() {
        routePolicies.activate("test-failover-disabled", List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        List<Map<String, Object>> attempts = attempts();
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst().get("provider")).isEqualTo(DeadGateway.PROVIDER);
        assertThat(attempts.getFirst().get("status")).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForObject("SELECT state FROM recovery_task", String.class)).isEqualTo("PENDING");
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    @Test
    void circuitRejectionStillFailsOverWhenDisabled() {
        routePolicies.activate("test-failover-ab", List.of(Rule.of("*", "*", "A", "B")));
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(attempts().getFirst().get("provider")).isEqualTo("B");
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void bulkheadRejectionStillFailsOverWhenDisabled() {
        routePolicies.activate("test-failover-ab", List.of(Rule.of("*", "*", "A", "B")));
        List<Runnable> releases = new ArrayList<>();
        var bulkhead = providerCircuits.bulkhead("A");
        try {
            // A Bulkhead가 가득 차면 A가 NOT_SENT(BULKHEAD_FULL)가 되고 B로 우회한다
            while (bulkhead.tryAcquirePermission()) {
                releases.add(bulkhead::onComplete);
            }
            PayOutcome outcome = pay();

            assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
            List<Map<String, Object>> attempts = attempts();
            assertThat(attempts).hasSize(2);
            assertThat(attempts.get(0).get("not_sent_reason")).isEqualTo("BULKHEAD_FULL");
            assertThat(attempts.get(1).get("provider")).isEqualTo("B");
        } finally {
            releases.forEach(Runnable::run);
        }
    }
}
