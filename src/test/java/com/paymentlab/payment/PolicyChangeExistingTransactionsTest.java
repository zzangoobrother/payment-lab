package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 정책에서 결제사 A를 뺀 뒤에도 A에서 만들어진 기존 거래는 A에서만 처리되는지 검증한다.
 * 설정에서 A가 사라진 경우는 B로 대체하지 않고 취소를 503으로 거절한다.
 */
class PolicyChangeExistingTransactionsTest extends RecoveryScenarios {

    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;

    @AfterEach
    void restore() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private long cancelAttemptCount(long paymentId) {
        return count("""
                SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL'""", paymentId);
    }

    /** 순수 회귀 방지: B 전용 정책으로 바뀌어도 A의 UNKNOWN 조회와 A의 PAID 취소는 A로만 간다. */
    @Test
    void existingAuthorizationsStayWithOriginalProviderAfterPolicySwitchToB() {
        testOrders.create("O-PC1", Channel.ONLINE, AMOUNT);
        long unknownId = paymentService.pay(command("K-PC1", "O-PC1", AMOUNT, "mock-delay-3000")).view().paymentId();
        assertThat(paymentStatus(unknownId)).isEqualTo("UNKNOWN");
        long paidId = paidPayment("O-PC2");

        routePolicies.activate("test-b-only", List.of(Rule.of("*", "*", "B")));

        CancelOutcome cancelled = cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "c-pc2", paidId));
        assertThat(cancelled.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGatewayB.stats().cancelCalls()).isZero();

        testTime.advance(Duration.ofMinutes(10));
        worker.runOnce("pc-worker");

        assertThat(paymentStatus(unknownId)).isEqualTo("PAID");
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
        assertThat(mockGatewayB.stats().inquireCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    /** 원승인 결제사가 설정에서 사라졌으면 B로 대체하지 않고 TX1에서 503으로 거절한다. */
    @Test
    void cancelIs503WhenAuthorizationProviderIsNoLongerConfigured() {
        long paymentId = paidPayment("O-PC3");
        jdbcTemplate.update("""
                UPDATE payment_attempt SET provider = 'GONE' WHERE leg_id IN
                (SELECT id FROM payment_leg WHERE payment_id = ?)""", paymentId);

        assertThatThrownBy(() -> cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "c-pc3", paymentId)))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PROVIDER_UNAVAILABLE));

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelAttemptCount(paymentId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'")).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(mockGatewayB.stats().cancelCalls()).isZero();
    }
}
