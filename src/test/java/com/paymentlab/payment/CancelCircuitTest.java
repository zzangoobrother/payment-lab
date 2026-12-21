package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 원거래(승인 원장) 결제사의 회로가 열린 취소는 접수 전에 503으로 거절되는지 검증한다. */
class CancelCircuitTest extends RecoveryScenarios {

    @DynamicPropertySource
    static void deadProviders(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER);
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER_2);
    }

    @Autowired
    CancelService cancelService;
    @Autowired
    CancelPreparation cancelPreparation;
    @Autowired
    PaymentRepository payments;
    @Autowired
    PaymentLegRepository legs;
    @Autowired
    PaymentAttemptRepository attemptRepository;
    @Autowired
    PlatformTransactionManager transactionManager;

    @AfterEach
    void restore() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private CancelOutcome cancel(String key, long paymentId) {
        return cancelService.cancel(new CancelCommand(key, paymentId));
    }

    private long cancelAttemptCount(long paymentId) {
        return count("""
                SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL'""", paymentId);
    }

    private long cancelIdempotencyRows() {
        return count("SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'");
    }

    private void assertUnavailable(String key, long paymentId) {
        assertThatThrownBy(() -> cancel(key, paymentId)).isInstanceOfSatisfying(PaymentException.class,
                e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PROVIDER_UNAVAILABLE));
    }

    @Test
    void cancelIs503WhenOriginalProviderCircuitOpen() {
        long paymentId = paidPayment("O-CC1");
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        assertUnavailable("c-1", paymentId);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId)).isEqualTo("APPROVED");
        assertThat(cancelAttemptCount(paymentId)).isZero();
        assertThat(cancelIdempotencyRows()).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isZero();
    }

    @Test
    void sameKeyCancelSucceedsAfterCircuitRecovers() {
        long paymentId = paidPayment("O-CC2");
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
        assertUnavailable("c-1", paymentId);

        providerCircuits.resetAll();
        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancelAttemptCount(paymentId)).isEqualTo(1);
    }

    @Test
    void cancelGoesToOriginalProviderAfterFailover() {
        routePolicies.activate("test-cancel-failover", List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
        testOrders.create("O-CC3", Channel.ONLINE, AMOUNT);
        PayOutcome paid = paymentService.pay(command("PAY-CC3", "O-CC3", AMOUNT, "mock-approve"));
        long paymentId = paid.view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(mockGatewayB.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        String provider = jdbcTemplate.queryForObject("""
                SELECT a.provider FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL'""", String.class, paymentId);
        assertThat(provider).isEqualTo("B");
    }

    @Test
    void retryAfterCancelNotProcessedUsesAuthorizationReference() {
        routePolicies.activate("test-cancel-failover", List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
        testOrders.create("O-CC4", Channel.ONLINE, AMOUNT);
        long paymentId = paymentService.pay(command("PAY-CC4", "O-CC4", AMOUNT, "mock-approve")).view().paymentId();
        // 취소를 TX1까지만 진행(전송 전 중단)한 뒤 확정 미처리로 PAID에 복귀시킨다. 활성 시도는 NOT_SENT 취소 시도가 된다
        cancelPreparation.prepare(new CancelCommand("c-1", paymentId));
        long cancelAttemptId = ((Number) jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL'""", Long.class, paymentId)).longValue();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
            PaymentLeg leg = legs.findForUpdateById(attemptRepository.findLegIdById(cancelAttemptId).orElseThrow())
                    .orElseThrow();
            PaymentAttempt attempt = attemptRepository.findForUpdateById(cancelAttemptId).orElseThrow();
            applier.cancelNotProcessed(payment, leg, attempt, Instant.now());
        });
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(attemptStatus(cancelAttemptId)).isEqualTo("NOT_SENT");
        long attemptsBefore = cancelAttemptCount(paymentId);
        long rowsBefore = cancelIdempotencyRows();

        // 활성 시도(취소 NOT_SENT)가 아니라 승인 원장의 결제사(B)로 판정한다
        providerCircuits.circuitBreaker("B").transitionToForcedOpenState();
        assertUnavailable("c-2", paymentId);
        assertThat(cancelAttemptCount(paymentId)).isEqualTo(attemptsBefore);
        assertThat(cancelIdempotencyRows()).isEqualTo(rowsBefore);

        providerCircuits.resetAll();
        assertThat(cancel("c-2", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(mockGatewayB.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void halfOpenAllowsCancelWithoutUsingPermits() {
        long paymentId = paidPayment("O-CC5");
        CircuitBreaker breaker = providerCircuits.circuitBreaker("A");
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        // 취소가 허가를 쓰지 않았다면 허용 수만큼 여전히 얻을 수 있다
        int permitted = breaker.getCircuitBreakerConfig().getPermittedNumberOfCallsInHalfOpenState();
        for (int i = 0; i < permitted; i++) {
            assertThat(breaker.tryAcquirePermission()).as("허가 %d", i + 1).isTrue();
        }
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }

    @Test
    void replayAndStateErrorsWinOver503() {
        long paymentId = paidPayment("O-CC6");
        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        // 같은 키 재생과 CANCELED 상태 응답은 503보다 먼저다
        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancel("c-2", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        long unknownId = paidPayment("O-CC7");
        jdbcTemplate.update("UPDATE payment SET status = 'UNKNOWN' WHERE id = ?", unknownId);
        assertThatThrownBy(() -> cancel("c-3", unknownId)).isInstanceOfSatisfying(PaymentException.class,
                e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PAYMENT_NOT_CANCELABLE));
    }
}
