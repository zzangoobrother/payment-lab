package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelHooks;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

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
    @MockitoSpyBean
    CancelHooks hooks;
    @Autowired
    RecoveryWorker worker;

    private static final long WAIT_SECONDS = 5;
    private static final String OWNER = "cancel-circuit-worker";

    @AfterEach
    void restore() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private CancelOutcome cancel(String key, long paymentId) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId));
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

    /** 503 검사와 무관한 라우팅 회귀 방지: 우회로 B에서 승인된 결제의 취소는 A가 아닌 B로 간다. */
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
        // 취소를 TX1까지만 진행(결제사 전송 전 중단)한 뒤, 시계를 유효 기한 너머로 옮겨 복구 작업자가 확정 미처리로 전환하게 한다
        cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        long cancelAttemptId = cancelAttemptId(paymentId);
        testTime.advance(Duration.ofMinutes(6));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(attemptStatus(cancelAttemptId)).isEqualTo("NOT_SENT");
        assertThat(taskRow(cancelAttemptId).get("state")).isEqualTo("DONE");
        // 활성 시도는 NOT_SENT 취소 시도 그대로다. 그래서 활성 시도로 결제사를 정하면 안 된다
        Object active = jdbcTemplate.queryForObject("SELECT active_attempt_id FROM payment_leg WHERE payment_id = ?",
                Object.class, paymentId);
        assertThat(((Number) active).longValue()).isEqualTo(cancelAttemptId);
        long attemptsBefore = cancelAttemptCount(paymentId);
        long rowsBefore = cancelIdempotencyRows();

        // 판정 기준은 승인 원장의 결제사(B)다. 도달 가능한 상태에서는 활성 시도의 결제사와 값이 같아
        // 이 테스트만으로 둘을 구분하지는 못하며, 원장 기준 조회는 코드로 보장한다
        providerCircuits.circuitBreaker("B").transitionToForcedOpenState();
        assertUnavailable("c-2", paymentId);
        assertThat(cancelAttemptCount(paymentId)).isEqualTo(attemptsBefore);
        assertThat(cancelIdempotencyRows()).isEqualTo(rowsBefore);

        providerCircuits.resetAll();
        assertThat(cancel("c-2", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(mockGatewayB.stats().cancelCalls()).isEqualTo(1);
    }

    private long cancelAttemptId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL' ORDER BY a.attempt_no DESC LIMIT 1""",
                Long.class, paymentId);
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

        // 두 결제 모두 A가 닫힌 동안 실제로 A에서 처리한다. 응답 유실로 만든 UNKNOWN은 A가 열려도 409가 우선한다
        providerCircuits.resetAll();
        testOrders.create("O-CC7", Channel.ONLINE, AMOUNT);
        long unknownId = paymentService.pay(command("PAY-CC7", "O-CC7", AMOUNT, "mock-delay-3000")).view().paymentId();
        assertThat(paymentStatus(unknownId)).isEqualTo("UNKNOWN");
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
        assertThatThrownBy(() -> cancel("c-3", unknownId)).isInstanceOfSatisfying(PaymentException.class,
                e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PAYMENT_NOT_CANCELABLE));
    }

    /** X가 멱등 행 없음을 확인한 뒤 멈춘 사이 같은 키의 Y가 거절로 끝나고 회로가 열려도, X는 503이 아니라 Y의 결과를 재생한다. */
    @Test
    void sameKeyConcurrentCancelReplaysEvenIfCircuitOpened() throws Exception {
        long paymentId = paidPayment("O-CC8");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        CountDownLatch xPaused = new CountDownLatch(1);
        CountDownLatch xResume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                xPaused.countDown();
                if (!xResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterIdempotencyMiss(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CancelOutcome> x = executor.submit(() -> cancel("c-same", paymentId));
            assertThat(xPaused.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            CancelOutcome y = cancel("c-same", paymentId);
            assertThat(y.kind()).isEqualTo(CancelResultKind.REJECTED);
            assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
            providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
            xResume.countDown();

            CancelOutcome xOutcome = x.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(xOutcome.kind()).isEqualTo(y.kind());
            assertThat(xOutcome.view()).isEqualTo(y.view());
        } finally {
            xResume.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelAttemptCount(paymentId)).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        // 새 키는 여전히 503이다
        assertUnavailable("c-new", paymentId);
    }

    /** X가 멱등 행 없음을 확인한 뒤 멈춘 사이 같은 키의 Y가 거절로 끝나고 회로가 열리면, X는 Y의 결과를 재생한다. */
    private void assertSameKeyReplaysAfterCircuitOpened(long paymentId) throws Exception {
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        CountDownLatch xPaused = new CountDownLatch(1);
        CountDownLatch xResume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                xPaused.countDown();
                if (!xResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterIdempotencyMiss(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CancelOutcome> x = executor.submit(() -> cancel("c-same", paymentId));
            assertThat(xPaused.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            CancelOutcome y = cancel("c-same", paymentId);
            assertThat(y.kind()).isEqualTo(CancelResultKind.REJECTED);
            providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
            xResume.countDown();

            CancelOutcome xOutcome = x.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(xOutcome.kind()).isEqualTo(y.kind());
            assertThat(xOutcome.view()).isEqualTo(y.view());
        } finally {
            xResume.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** 회원 2가 자기 결제를 같은 키 'c-same'으로 먼저 취소해 둔다. */
    private void cancelByOtherMemberWithSameKey() {
        Caller other = TestCallers.member(2);
        testOrders.create("O-CC-OTHER", Channel.ONLINE, 2, AMOUNT);
        long otherId = paymentService.pay(new PayCommand(other, "PAY-CC-OTHER", "O-CC-OTHER", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT))), "mock-approve")).view().paymentId();
        assertThat(cancelService.cancel(new CancelCommand(other, "c-same", otherId)).kind())
                .isEqualTo(CancelResultKind.CANCELED);
    }

    /** 회로가 열려 있을 때의 재조회는 다른 회원의 같은 키 행이 있어도 자기 행을 재생한다. */
    @Test
    void circuitOpenRecheckReplaysOwnRowNotOthers() throws Exception {
        cancelByOtherMemberWithSameKey();
        long paymentId = paidPayment("O-CC9");
        long callsBefore = mockGateway.stats().cancelCalls();

        assertSameKeyReplaysAfterCircuitOpened(paymentId);

        assertThat(mockGateway.stats().cancelCalls() - callsBefore).isEqualTo(1);
    }

    /** 자기 행이 없으면 다른 회원의 같은 키 행은 보지 않고 503이다. */
    @Test
    void circuitOpenRecheckIgnoresOthersRow() {
        cancelByOtherMemberWithSameKey();
        long paymentId = paidPayment("O-CC10");
        long callsBefore = mockGateway.stats().cancelCalls();
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        assertUnavailable("c-same", paymentId);

        assertThat(mockGateway.stats().cancelCalls() - callsBefore).isZero();
        assertThat(count("SELECT COUNT(*) FROM idempotency_request"
                + " WHERE operation = 'CANCEL_PAYMENT' AND payment_id = ?", paymentId)).isZero();
    }
}
