package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Phase 2c 인수 테스트(회로 자동 전이). FORCED_OPEN이나 강제 전이를 쓰지 않고, 응답 timeout 실패를 실제로 쌓아 OPEN을 만든다.
 * Resilience4j의 OPEN → HALF_OPEN 자동 전이는 앱 테스트 시계가 아니라 실제 시간으로 동작하므로,
 * 이 클래스의 컨텍스트만 OPEN 유지 시간을 짧게(5초) 두고 조건 폴링으로 기다린다.
 * 폴링 상한(10초)은 일반 대기 규칙(5초)과 달리 설정한 OPEN 유지 시간이 정하는 한계다.
 */
@TestPropertySource(properties = {
        "payment.gateway.resilience.sliding-window-size=3",
        "payment.gateway.resilience.minimum-number-of-calls=3",
        "payment.gateway.resilience.wait-duration-in-open-state=5s",
        // 응답 지연 토큰(mock-delay-1000)이 빠르게 timeout이 되게 한다
        "payment.gateway.providers.A.read-timeout=200ms",
        "payment.gateway.providers.B.read-timeout=200ms"})
class RoutingAutoTransitionAcceptanceTest extends RecoveryScenarios {

    private static final long POLL_CAP_MILLIS = 10_000;
    private int orderSeq;

    @AfterEach
    void restore() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private PayOutcome payNewOrder(String token) {
        int n = ++orderSeq;
        testOrders.create("O-AT-" + n, Channel.ONLINE, AMOUNT);
        return paymentService.pay(command("K-AT-" + n, "O-AT-" + n, AMOUNT, token));
    }

    /** 정책을 해당 결제사 하나로 좁혀 응답 timeout 실패를 쌓아 회로를 실제로 연다. */
    private void openByRealFailures(String provider) {
        routePolicies.activate("at-" + provider, List.of(Rule.of("*", "*", provider)));
        for (int i = 0; i < 3; i++) {
            assertThat(payNewOrder("mock-delay-1000").view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        }
        assertThat(providerCircuits.circuitBreaker(provider).getState()).isEqualTo(CircuitBreaker.State.OPEN);
        routePolicies.restoreSeed();
    }

    private void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + POLL_CAP_MILLIS * 1_000_000;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("시간 내에 조건이 충족되지 않았습니다: " + what);
            }
            Thread.sleep(25);
        }
    }

    /** 리뷰 P1: 실패 누적으로 OPEN → 트래픽 없이 자동 HALF_OPEN → 승인 3건 → CLOSED. */
    @Test
    void openRecoversToClosedThroughHalfOpenWithoutTraffic() throws Exception {
        openByRealFailures("A");
        long callsAtOpen = mockGateway.stats().authorizeCalls();

        awaitTrue(() -> providerCircuits.circuitBreaker("A").getState() == CircuitBreaker.State.HALF_OPEN,
                "A가 HALF_OPEN으로 자동 전이");

        // 전이는 트래픽 없이 일어났다
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(callsAtOpen);
        for (int i = 0; i < 3; i++) {
            PayOutcome outcome = payNewOrder("mock-approve");
            assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
            List<Map<String, Object>> last = jdbcTemplate.queryForList(
                    "SELECT provider, status FROM payment_attempt WHERE id = (SELECT MAX(id) FROM payment_attempt)");
            assertThat(last.getFirst().get("provider")).isEqualTo("A");
            assertThat(last.getFirst().get("status")).isEqualTo("SUCCEEDED");
        }
        assertThat(providerCircuits.circuitBreaker("A").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    /** 리뷰 P1: A·B 모두 실제 실패로 OPEN이면 503, 유지 시간이 지나면 수동 초기화 없이 같은 키가 승인된다. */
    @Test
    void t05_allOpenIs503ThenRecoversWithoutManualReset() throws Exception {
        openByRealFailures("B");
        openByRealFailures("A");
        int n = ++orderSeq;
        String order = "O-AT-" + n;
        testOrders.create(order, Channel.ONLINE, AMOUNT);

        // 타이밍이 어긋나면(먼저 연 회로가 이미 HALF_OPEN) 원인이 바로 드러나게 한다
        assertThat(providerCircuits.isOpen("B")).as("B OPEN").isTrue();
        assertThat(providerCircuits.isOpen("A")).as("A OPEN").isTrue();
        assertThatThrownBy(() -> paymentService.pay(command("K-AT-503", order, AMOUNT, "mock-approve")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PROVIDER_UNAVAILABLE));
        assertThat(count("SELECT COUNT(*) FROM idempotency_request WHERE idem_key = ?", "K-AT-503")).isZero();

        // 수동 초기화 없이 자동 전이만으로 후보가 생긴다
        awaitTrue(() -> !providerCircuits.isOpen("A") || !providerCircuits.isOpen("B"), "한 결제사가 HALF_OPEN으로 자동 전이");
        PayOutcome outcome = paymentService.pay(command("K-AT-503", order, AMOUNT, "mock-approve"));

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(outcome.created()).isTrue();
    }
}
