package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Phase 2c 인수 테스트(T05). 결제사 장애 때 경로 선택·우회·복구가 설계 6절대로 동작하는지 본다.
 * 서비스 계층을 직접 호출하고(503은 PaymentException), 복구는 RecoveryWorker.runOnce와 테스트 시계로 진행한다.
 * 실제 시간 기반 자동 전이(OPEN → HALF_OPEN)는 짧은 OPEN 유지 시간을 쓰는 별도 클래스에서 검증한다.
 */
class RoutingAcceptanceTest extends RecoveryScenarios {

    private static final String ORDER = "O-T05";
    private static final String KEY = "K-T05";

    @DynamicPropertySource
    static void deadProvider(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER);
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER_2);
    }

    @Autowired
    RecoveryWorker worker;

    @AfterEach
    void restore() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private PayOutcome pay(String key, String token) {
        return paymentService.pay(command(key, ORDER, AMOUNT, token));
    }

    private List<Map<String, Object>> attempts(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT a.* FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? ORDER BY a.attempt_no""", paymentId);
    }

    private long authLedgerCount() {
        return count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'");
    }

    private void assertProviderUnavailable(String key) {
        assertThatThrownBy(() -> pay(key, "mock-approve")).isInstanceOfSatisfying(PaymentException.class,
                e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PROVIDER_UNAVAILABLE));
    }

    /** §6-1: A 회로가 열려 있으면 새 결제는 처음부터 B로 간다. */
    @Test
    void t05_newPaymentGoesToBWhileAOpen() {
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);
        providerCircuits.circuitBreaker("A").transitionToOpenState();

        PayOutcome outcome = pay(KEY, "mock-approve");

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst().get("provider")).isEqualTo("B");
        assertThat(attempts.getFirst().get("route_policy_version")).isEqualTo("2026-12-20.1");
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);
        assertThat(authLedgerCount()).isEqualTo(1);
    }

    /** §6-2: 이미 A에 보낸 승인은 A 회로가 열려도 A에 조회해 확정한다. B는 승인하지 않는다. */
    @Test
    void t05_alreadySentToAIsResolvedByInquiringA() {
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);
        PayOutcome outcome = pay(KEY, "mock-delay-3000");
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        long paymentId = outcome.view().paymentId();

        providerCircuits.circuitBreaker("A").transitionToOpenState();
        testTime.advance(Duration.ofMinutes(10));
        int processed = worker.runOnce("t05-worker");

        assertThat(processed).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(attempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().inquireCalls()).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
        assertThat(authLedgerCount()).isEqualTo(1);
    }

    /** §6-3·4: 연결 거부는 같은 결제에서 B로 우회하고, 응답 timeout은 우회하지 않는다. */
    @Test
    void t05_connectRefusedVsResponseTimeout() {
        // 연결 거부: DEAD → B
        routePolicies.activate("t05-dead-b", List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);

        PayOutcome refused = pay(KEY, "mock-approve");

        assertThat(refused.view().status()).isEqualTo(PaymentStatus.PAID);
        List<Map<String, Object>> attempts = attempts(refused.view().paymentId());
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("provider")).isEqualTo(DeadGateway.PROVIDER);
        assertThat(attempts.get(0).get("status")).isEqualTo("NOT_SENT");
        assertThat(attempts.get(0).get("not_sent_reason")).isEqualTo("CONNECT_FAILED");
        assertThat(attempts.get(1).get("provider")).isEqualTo("B");
        assertThat(attempts.get(1).get("status")).isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject("SELECT state FROM recovery_task WHERE attempt_id = ?", String.class,
                attempts.get(0).get("id"))).isEqualTo("DONE");
        assertThat(authLedgerCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);

        // 응답 timeout: A에서 UNKNOWN으로 끝나고 B 승인은 0건
        routePolicies.activate("t05-a-b", List.of(Rule.of("*", "*", "A", "B")));
        mockGatewayB.reset();
        testOrders.create("O-T05-2", Channel.ONLINE, AMOUNT);

        PayOutcome timedOut = paymentService.pay(command("K-T05-2", "O-T05-2", AMOUNT, "mock-delay-3000"));

        assertThat(timedOut.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(attempts(timedOut.view().paymentId())).hasSize(1);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
    }

    /** §6-5: 모든 후보 회로가 OPEN이면 503이고 아무것도 저장하지 않는다. 회복 뒤 같은 키가 정상 처리된다. */
    @Test
    void t05_allCircuitsOpenIs503WithNothingSaved() {
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);
        providerCircuits.circuitBreaker("A").transitionToOpenState();
        providerCircuits.circuitBreaker("B").transitionToOpenState();

        assertProviderUnavailable(KEY);

        assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
        assertThat(count("SELECT COUNT(*) FROM idempotency_request")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();

        providerCircuits.circuitBreaker("A").transitionToHalfOpenState();
        PayOutcome outcome = pay(KEY, "mock-approve");
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(outcome.created()).isTrue();
    }

    /** 리뷰 P1: A 연결 실패 → B 승인 응답 유실. 복구 조회는 B에만 가고 PAID로 확정되며 AUTH 원장은 1건이다. */
    @Test
    void failoverThenBResponseLostIsRecoveredFromBOnly() {
        routePolicies.activate("t05-dead-b", List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);

        PayOutcome outcome = pay(KEY, "mock-delay-3000");

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        long paymentId = outcome.view().paymentId();
        assertThat(attempts(paymentId)).extracting(a -> a.get("provider")).containsExactly(DeadGateway.PROVIDER, "B");

        testTime.advance(Duration.ofMinutes(10));
        worker.runOnce("t05-worker");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        ArgumentCaptor<InquiryRequest> captor = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, atLeastOnce()).inquire(captor.capture());
        assertThat(captor.getAllValues()).extracting(InquiryRequest::provider).containsOnly("B");
        assertThat(mockGateway.stats().inquireCalls()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(authLedgerCount()).isEqualTo(1);
    }

    /**
     * 리뷰 P2: 모든 후보가 HALF_OPEN 허가를 소진하면 외부 승인 없이 201 FAILED다.
     * 거절은 회로 집계에서 빠지므로 진행 중이던 호출이 정상 완료되면 회로가 CLOSED가 된다.
     */
    @Test
    void halfOpenPermitsExhaustedOnAllCandidates() {
        testOrders.create(ORDER, Channel.ONLINE, AMOUNT);
        List<CircuitBreaker> breakers = List.of(providerCircuits.circuitBreaker("A"),
                providerCircuits.circuitBreaker("B"));
        for (CircuitBreaker breaker : breakers) {
            breaker.transitionToOpenState();
            breaker.transitionToHalfOpenState();
            // 진행 중인 호출 3건이 허용 수를 모두 쓴 상태(tryAcquirePermission으로 모의하고, 완료는 아래에서 onSuccess로 모의한다)
            for (int i = 0; i < 3; i++) {
                assertThat(breaker.tryAcquirePermission()).isTrue();
            }
        }

        PayOutcome outcome = pay(KEY, "mock-approve");

        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts).hasSize(2);
        assertThat(attempts).allSatisfy(a -> {
            assertThat(a.get("status")).isEqualTo("NOT_SENT");
            assertThat(a.get("not_sent_reason")).isEqualTo("CIRCUIT_OPEN");
        });
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(authLedgerCount()).isZero();

        // 진행 중이던 3건이 정상 완료되면 거절이 집계에 없었으므로 CLOSED가 된다
        for (CircuitBreaker breaker : breakers) {
            for (int i = 0; i < 3; i++) {
                breaker.onSuccess(1, TimeUnit.MILLISECONDS);
            }
            assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }
}
