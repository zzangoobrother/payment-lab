package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies.Rule;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 같은 결제 안에서 연결 실패·회로 OPEN·Bulkhead 포화 시 다음 결제사로 우회하는 TX2'를 검증한다. */
class PaymentFailoverTest extends RecoveryScenarios {

    private static final String ORDER = "O-FO";
    private static final String POLICY = "test-failover";
    private static final long WAIT_SECONDS = 5;

    @DynamicPropertySource
    static void deadProviders(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER);
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER_2);
    }

    @Autowired
    RecoveryWorker worker;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    RecoveryScheduling recoveryScheduling;

    @BeforeEach
    void routeDeadThenB() {
        routePolicies.activate(POLICY, List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
    }

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private PayOutcome pay(String key, String orderRef, String token) {
        return paymentService.pay(command(key, orderRef, 80_000, token));
    }

    private PayOutcome pay() {
        testOrders.create(ORDER, Channel.ONLINE, 80_000);
        return pay("K-FO", ORDER, "mock-approve");
    }

    private List<Map<String, Object>> attempts(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT a.* FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? ORDER BY a.attempt_no""", paymentId);
    }

    private String taskState(Object attemptId) {
        return jdbcTemplate.queryForObject("SELECT state FROM recovery_task WHERE attempt_id = ?", String.class,
                attemptId);
    }

    private long count(String sql) {
        return jdbcTemplate.queryForObject(sql, Long.class);
    }

    private Object legActiveAttemptId(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT active_attempt_id FROM payment_leg WHERE payment_id = ?",
                Object.class, paymentId);
    }

    @Test
    void connectFailureFailsOverToNextProviderInSamePayment() {
        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        long paymentId = outcome.view().paymentId();
        List<Map<String, Object>> attempts = attempts(paymentId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("provider")).isEqualTo("DEAD");
        assertThat(attempts.get(0).get("status")).isEqualTo("NOT_SENT");
        assertThat(attempts.get(0).get("not_sent_reason")).isEqualTo("CONNECT_FAILED");
        assertThat(attempts.get(1).get("provider")).isEqualTo("B");
        assertThat(attempts.get(1).get("status")).isEqualTo("SUCCEEDED");
        assertThat(attempts.get(0).get("route_policy_version")).isEqualTo(POLICY)
                .isEqualTo(attempts.get(1).get("route_policy_version"));
        assertThat(taskState(attempts.get(0).get("id"))).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'")).isEqualTo(1);
        assertThat(legActiveAttemptId(paymentId)).isEqualTo(attempts.get(1).get("id"));
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);
    }

    @Test
    void failoverCommitsAllChangesBeforeCallingNextProvider() throws Exception {
        AtomicReference<Map<String, Object>> seen = new AtomicReference<>();
        AtomicReference<Boolean> transactionActive = new AtomicReference<>();
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            if ("B".equals(request.provider())) {
                // B 호출이 트랜잭션 안에서 일어나면 안 된다
                transactionActive.set(TransactionSynchronizationManager.isActualTransactionActive());
                // 다른 스레드(독립된 연결)는 커밋된 상태만 본다. B 전송 전에 조회를 끝낸다
                seen.set(CompletableFuture.supplyAsync(() -> jdbcTemplate.queryForMap("""
                        SELECT (SELECT COUNT(*) FROM payment_attempt) AS attempts,
                               (SELECT status FROM payment_attempt WHERE attempt_no = 1) AS first_status,
                               (SELECT t.state FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id
                                 WHERE a.attempt_no = 1) AS first_task,
                               (SELECT status FROM payment_attempt WHERE attempt_no = 2) AS second_status,
                               (SELECT t.state FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id
                                 WHERE a.attempt_no = 2) AS second_task,
                               (SELECT COUNT(*) FROM payment_leg l JOIN payment_attempt a ON a.id = l.active_attempt_id
                                 WHERE a.attempt_no = 2) AS active_is_second""")).get(WAIT_SECONDS, TimeUnit.SECONDS));
            }
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());

        pay();

        assertThat(transactionActive.get()).isFalse();
        Map<String, Object> state = seen.get();
        assertThat(state).isNotNull();
        assertThat(((Number) state.get("attempts")).intValue()).isEqualTo(2);
        assertThat(state.get("first_status")).isEqualTo("NOT_SENT");
        assertThat(state.get("first_task")).isEqualTo("DONE");
        assertThat(state.get("second_status")).isEqualTo("SENDING");
        assertThat(state.get("second_task")).isEqualTo("PENDING");
        assertThat(((Number) state.get("active_is_second")).intValue()).isEqualTo(1);
    }

    @Test
    void responseTimeoutNeverFailsOver() {
        routePolicies.activate("test-failover-ab", List.of(Rule.of("*", "*", "A", "B")));
        testOrders.create(ORDER, Channel.ONLINE, 80_000);

        PayOutcome outcome = pay("K-FO", ORDER, "mock-delay-3000");

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(attempts(outcome.view().paymentId())).hasSize(1);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
    }

    @Test
    void allCandidatesNotSentFailsPayment() {
        routePolicies.activate("test-failover-dead2", List.of(Rule.of("*", "*", "DEAD", "DEAD2")));

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
        long paymentId = outcome.view().paymentId();
        List<Map<String, Object>> attempts = attempts(paymentId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("status")).isEqualTo("NOT_SENT");
        assertThat(attempts.getLast().get("provider")).isEqualTo("DEAD2");
        assertThat(attempts.getLast().get("status")).isEqualTo("NOT_SENT");
        assertThat(attempts.getLast().get("not_sent_reason")).isEqualTo("CONNECT_FAILED");

        // 같은 키는 FAILED로 재생된다
        PayOutcome replay = pay("K-FO", ORDER, "mock-approve");
        assertThat(replay.created()).isFalse();
        assertThat(replay.view().paymentId()).isEqualTo(paymentId);
        assertThat(replay.view().status()).isEqualTo(PaymentStatus.FAILED);

        // 새 키로 다시 결제할 수 있다
        routePolicies.activate("test-failover-b", List.of(Rule.of("*", "*", "B")));
        PayOutcome retry = pay("K-FO-2", ORDER, "mock-approve");
        assertThat(retry.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(retry.view().paymentId()).isNotEqualTo(paymentId);
    }

    @Test
    void connectFailureWithoutRemainingCandidateFailsPayment() {
        routePolicies.activate("test-failover-dead-only", List.of(Rule.of("*", "*", "DEAD")));

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(attempts(outcome.view().paymentId())).hasSize(1);
    }

    private void setLease(Instant leaseUntil) {
        jdbcTemplate.update("UPDATE recovery_task SET lease_owner = 'w-other', lease_until = ?",
                LocalDateTime.ofInstant(leaseUntil, ZoneOffset.UTC));
    }

    /** DEAD 호출이 끝난 직후(우회 직전)에 작업 행을 바꿔 둔다. */
    private void beforeFailover(Runnable action) throws Exception {
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            Object result = invocation.callRealMethod();
            if (DeadGateway.PROVIDER.equals(request.provider())) {
                action.run();
            }
            return result;
        }).when(gateway).authorize(any());
    }

    private void assertFailoverBlocked(PayOutcome outcome) {
        // 차단되면 #1 SENDING·작업 PENDING 그대로, 새 시도 0, B 호출 0, 응답은 비최종(202)
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PROCESSING);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst().get("status")).isEqualTo("SENDING");
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    @Test
    void claimedTaskBlocksFailover() throws Exception {
        beforeFailover(() -> setLease(testTime.now().plusSeconds(30)));

        PayOutcome outcome = pay();

        assertFailoverBlocked(outcome);
        assertThat(taskState(attempts(outcome.view().paymentId()).getFirst().get("id"))).isEqualTo("PENDING");
    }

    @Test
    void leaseEndingExactlyNowStillBlocksFailover() throws Exception {
        beforeFailover(() -> setLease(testTime.now()));

        PayOutcome outcome = pay();

        assertFailoverBlocked(outcome);
    }

    @Test
    void expiredLeaseAllowsFailover() throws Exception {
        beforeFailover(() -> setLease(testTime.now().minusSeconds(1)));

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(attempts(outcome.view().paymentId())).hasSize(2);
    }

    @Test
    void parkedTaskBlocksFailover() throws Exception {
        beforeFailover(() -> jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                    last_failure = 'APPLY_ROLLBACK'"""));

        PayOutcome outcome = pay();

        assertFailoverBlocked(outcome);
        assertThat(taskState(attempts(outcome.view().paymentId()).getFirst().get("id"))).isEqualTo("PARKED");
    }

    @Test
    void failoverTransactionFailureDoesNotCallNextProvider() {
        // TX2'의 마지막 쓰기(새 작업 예약)까지 실제로 수행한 뒤 예외를 던져, 앞선 변경이 모두 롤백되는지 본다.
        // 첫 호출은 TX1의 작업 예약이므로 통과시키고 두 번째(우회) 호출에서만 던진다.
        // 포트 구현이 MANDATORY 전파라 스텁 선언도 트랜잭션 안에서 해야 한다(기존 테스트와 같은 방식)
        AtomicInteger calls = new AtomicInteger();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            invocation.callRealMethod();
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("주입된 실패");
            }
            return null;
        }).when(recoveryScheduling).scheduleInquiry(anyLong(), any(), any(), any()));

        PayOutcome outcome = pay();

        assertThat(calls.get()).isEqualTo(2);
        assertFailoverBlocked(outcome);
        long paymentId = outcome.view().paymentId();
        Object firstAttemptId = attempts(paymentId).getFirst().get("id");
        assertThat(taskState(firstAttemptId)).isEqualTo("PENDING");
        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isEqualTo(1);
        assertThat(legActiveAttemptId(paymentId)).isEqualTo(firstAttemptId);
        String firstRequestId = (String) attempts(paymentId).getFirst().get("merchant_request_id");

        // 시계를 lease 뒤로 옮기면 복구는 첫 결제사에 원래 요청 ID로만 조회한다
        testTime.advance(Duration.ofMinutes(10));
        worker.runOnce("worker-fo");

        ArgumentCaptor<InquiryRequest> captor = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, times(1)).inquire(captor.capture());
        assertThat(captor.getValue().provider()).isEqualTo(DeadGateway.PROVIDER);
        assertThat(captor.getValue().merchantRequestId()).isEqualTo(firstRequestId);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().inquireCalls()).isZero();
    }

    @Test
    void circuitOpenedAfterTx1IsSkippedDuringFailover() throws Exception {
        routePolicies.activate("test-failover-dead-a-b", List.of(Rule.of("*", "*", "DEAD", "A", "B")));
        // DEAD 호출이 끝난 직후(우회 결정 직전)에 A 회로를 연다. TX1에서는 A가 열려 있지 않았다
        beforeFailover(() -> providerCircuits.circuitBreaker("A").transitionToForcedOpenState());

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts).extracting(a -> a.get("provider")).containsExactly("DEAD", "B");
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void sameKeyDuringFailoverReplaysCurrentState() throws Exception {
        testOrders.create(ORDER, Channel.ONLINE, 80_000);
        CountDownLatch bEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            if ("B".equals(request.provider())) {
                bEntered.countDown();
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("해제 대기 시간 초과");
                }
            }
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<PayOutcome> first = executor.submit(() -> pay("K-FO", ORDER, "mock-approve"));
            assertThat(bEntered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            PayOutcome replay = pay("K-FO", ORDER, "mock-approve");

            assertThat(replay.created()).isFalse();
            assertThat(replay.view().status()).isEqualTo(PaymentStatus.PROCESSING);
            assertThat(attempts(replay.view().paymentId())).hasSize(2);
            release.countDown();
            assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS).view().status()).isEqualTo(PaymentStatus.PAID);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM payment_attempt")).isEqualTo(2);
    }

    @Test
    void crashBetweenFailoverAndSecondCallIsRecoveredByInquiry() {
        // B 호출 직전에 프로세스가 죽은 상황: B에는 요청이 도달하지 않았다
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            if ("B".equals(request.provider())) {
                throw new IllegalStateException("호출 전 중단");
            }
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PROCESSING);
        long paymentId = outcome.view().paymentId();
        assertThat(attempts(paymentId)).hasSize(2);
        assertThat(attempts(paymentId).get(1).get("status")).isEqualTo("SENDING");

        // 승인 유효 기한이 지난 뒤 복구가 B를 조회해 미처리를 확정한다
        testTime.advance(Duration.ofMinutes(10));
        int processed = worker.runOnce("worker-fo");

        assertThat(processed).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId))
                .isEqualTo("FAILED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(mockGatewayB.stats().approvedCount()).isZero();
        // 승인 요청을 보냈다가 거절된 것이 아니라, 아예 보내지 않았고 조회만 1번 갔다
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().inquireCalls()).isEqualTo(1);
    }

    @Test
    void policySwitchDuringFailoverKeepsOriginalVersion() {
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            Object result = invocation.callRealMethod();
            if (DeadGateway.PROVIDER.equals(request.provider())) {
                routePolicies.activate("test-failover-switched", List.of(Rule.of("*", "*", "A")));
            }
            return result;
        }).when(gateway).authorize(any());

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts.get(0).get("route_policy_version")).isEqualTo(POLICY);
        assertThat(attempts.get(1).get("route_policy_version")).isEqualTo(POLICY);
        assertThat(attempts.get(1).get("provider")).isEqualTo("B");

        // 이후 새 결제는 새 버전을 쓴다
        testOrders.create("O-FO-2", Channel.ONLINE, 80_000);
        PayOutcome next = pay("K-FO-2", "O-FO-2", "mock-approve");
        assertThat(attempts(next.view().paymentId()).getFirst().get("route_policy_version"))
                .isEqualTo("test-failover-switched");
        assertThat(attempts(next.view().paymentId()).getFirst().get("provider")).isEqualTo("A");
    }

    @Test
    void bulkheadFullOnAllCandidatesIs201FailedWithoutExternalCalls() {
        routePolicies.activate("test-failover-ab", List.of(Rule.of("*", "*", "A", "B")));
        List<Runnable> releases = new ArrayList<>();
        try {
            occupyBulkhead("A", releases);
            occupyBulkhead("B", releases);

            PayOutcome outcome = pay();

            assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
            List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
            assertThat(attempts).hasSize(2);
            assertThat(attempts).allSatisfy(a -> {
                assertThat(a.get("status")).isEqualTo("NOT_SENT");
                assertThat(a.get("not_sent_reason")).isEqualTo("BULKHEAD_FULL");
            });
            assertThat(mockGateway.stats().authorizeCalls()).isZero();
            assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
        } finally {
            releases.forEach(Runnable::run);
        }
    }

    private void occupyBulkhead(String provider, List<Runnable> releases) {
        var bulkhead = providerCircuits.bulkhead(provider);
        while (bulkhead.tryAcquirePermission()) {
            releases.add(bulkhead::onComplete);
        }
    }

    @Test
    void exhaustingCandidatesClosesEveryInquiryTask() {
        routePolicies.activate("test-failover-dead2", List.of(Rule.of("*", "*", "DEAD", "DEAD2")));

        PayOutcome outcome = pay();

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
        List<Map<String, Object>> attempts = attempts(outcome.view().paymentId());
        assertThat(attempts).hasSize(2);
        assertThat(attempts).allSatisfy(a -> assertThat(taskState(a.get("id"))).isEqualTo("DONE"));

        testTime.advance(Duration.ofMinutes(10));
        int processed = worker.runOnce("worker-fo");

        assertThat(processed).isZero();
        verify(gateway, never()).inquire(any());
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class,
                outcome.view().paymentId())).isEqualTo("FAILED");
    }
}
