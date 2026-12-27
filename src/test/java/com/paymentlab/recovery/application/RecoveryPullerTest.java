package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** 밀린 조회 앞당기기(설계 5.4). */
@ExtendWith(OutputCaptureExtension.class)
class RecoveryPullerTest extends RecoveryScenarios {

    private static final String OWNER = "puller-test";

    @Autowired
    RecoveryPuller puller;
    @Autowired
    RecoveryTaskRepository tasks;
    @Autowired
    AuthorizationInquiryHandler authorizationHandler;
    @Autowired
    CancelPreparation cancelPreparation;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    DataSource dataSource;

    @Test
    void pullsOnlyOutageTasksOfTheProvider() {
        // 당겨야 하는 것
        long authorization = prepareSending("O-AUTH", "mock-approve").attemptId();
        long paymentId = paidPayment("O-CANCEL");
        long cancellation = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "C-1", paymentId))
                .cancelAttemptId();
        // 당기면 안 되는 것
        List<Long> untouched = new ArrayList<>();
        String[] outcomes = {"NOT_FOUND", "PENDING", "INQUIRY_FAILED", "AMOUNT_MISMATCH", "CANCEL_CONFLICT", null};
        for (int i = 0; i < outcomes.length; i++) {
            untouched.add(prepareSending("O-OUT-" + i, "mock-approve").attemptId());
        }
        long failedApply = prepareSending("O-FAIL", "mock-approve").attemptId();
        long leased = prepareSending("O-LEASE", "mock-approve").attemptId();
        long parked = prepareSending("O-PARK", "mock-approve").attemptId();
        long done = prepareSending("O-DONE", "mock-approve").attemptId();
        long alreadyDue = prepareSending("O-DUE", "mock-approve").attemptId();
        long otherProvider = prepareSendingAtB("O-B").attemptId();
        long compensation = pendingCompensationAttempt("O-SEND");

        testTime.advance(Duration.ofSeconds(10));
        for (long attemptId : List.of(authorization, cancellation, failedApply, leased, parked, done, otherProvider,
                compensation)) {
            markNoResponse(attemptId, Duration.ofMinutes(5));
        }
        for (int i = 0; i < outcomes.length; i++) {
            markNoResponse(untouched.get(i), Duration.ofMinutes(5));
            set(untouched.get(i), "last_outcome = ?", outcomes[i]);
        }
        markNoResponse(alreadyDue, Duration.ZERO);
        set(failedApply, "apply_failure_count = 1");
        set(leased, "lease_owner = 'other', lease_until = ?", utcAfter(Duration.ofSeconds(30)));
        set(parked, "state = 'PARKED', parked_at = ?", utcAfter(Duration.ZERO));
        set(done, "state = 'DONE'");
        untouched.addAll(List.of(failedApply, leased, parked, done, alreadyDue, otherProvider, compensation));
        set(authorization, "retry_count = 3");
        testTime.advance(Duration.ofSeconds(1));
        set(cancellation, "retry_count = 2");

        List<Map<String, Object>> untouchedBefore = untouched.stream().map(this::taskRow).toList();
        Map<String, Object> authorizationBefore = taskRow(authorization);
        Map<String, Object> cancellationBefore = taskRow(cancellation);
        LocalDateTime nextCheckBefore = nextCheckAt(authorization);
        LocalDateTime now = utcAfter(Duration.ZERO);

        RecoveryPuller.PullResult result = puller.pull("A", testTime.now());

        assertThat(result).isEqualTo(new RecoveryPuller.PullResult(2, false, false));
        for (var pulled : List.of(Map.entry(authorization, authorizationBefore),
                Map.entry(cancellation, cancellationBefore))) {
            Map<String, Object> before = pulled.getValue();
            Map<String, Object> after = taskRow(pulled.getKey());
            assertThat(after.get("next_run_at")).isEqualTo(now);
            assertThat(after.get("updated_at")).isEqualTo(now);
            assertThat(((Number) after.get("version")).longValue())
                    .isEqualTo(((Number) before.get("version")).longValue() + 1);
            assertThat(after.get("retry_count")).isEqualTo(before.get("retry_count"));
            assertThat(after.get("last_outcome")).isEqualTo("NO_RESPONSE");
        }
        assertThat(nextCheckAt(authorization)).isEqualTo(nextCheckBefore);
        assertThat(untouched.stream().map(this::taskRow).toList()).isEqualTo(untouchedBefore);
        // 결제사 이름은 바이트로 비교한다
        assertThat(puller.pull("b", testTime.now())).isEqualTo(new RecoveryPuller.PullResult(0, false, false));
    }

    @Test
    void sameOrLaterFailureIsNotPulled() {
        long earlier = outage("O-1");
        long same = outage("O-2");
        long later = outage("O-3");
        testTime.advance(Duration.ofSeconds(10));
        Instant aliveAt = testTime.now();
        set(earlier, "updated_at = ?", utc(aliveAt.minusNanos(1_000)));
        set(same, "updated_at = ?", utc(aliveAt));
        set(later, "updated_at = ?", utc(aliveAt.plusSeconds(1)));
        Map<String, Object> sameBefore = taskRow(same);
        Map<String, Object> laterBefore = taskRow(later);

        assertThat(puller.pull("A", aliveAt)).isEqualTo(new RecoveryPuller.PullResult(1, true, false));

        assertThat(taskRow(earlier).get("next_run_at")).isEqualTo(utc(testTime.now()));
        assertThat(taskRow(same)).isEqualTo(sameBefore);
        assertThat(taskRow(later)).isEqualTo(laterBefore);
    }

    @Test
    void expiredLeaseIsPulled() {
        long task = outage("O-1");
        testTime.advance(Duration.ofSeconds(10));
        set(task, "lease_owner = 'dead', lease_until = ?", utcAfter(Duration.ofSeconds(-1)));

        assertThat(puller.pull("A", testTime.now()).pulled()).isEqualTo(1);
    }

    @Test
    void lockedRowIsSkippedWithoutWaiting() throws SQLException {
        long locked = outage("O-1");
        outage("O-2");
        testTime.advance(Duration.ofSeconds(10));
        Instant aliveAt = testTime.now();

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try {
                lockRow(other, "recovery_task", "attempt_id", locked);
                RecoveryPuller.PullResult result =
                        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> puller.pull("A", aliveAt));
                assertThat(result).isEqualTo(new RecoveryPuller.PullResult(1, false, false));
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }

        assertThat(puller.pull("A", aliveAt).pulled()).isEqualTo(1);
        assertThat(taskRow(locked).get("next_run_at")).isEqualTo(utc(testTime.now()));
    }

    @Test
    void pullNeverLocksAttempts() throws SQLException {
        long task = outage("O-1");
        testTime.advance(Duration.ofSeconds(10));
        Instant aliveAt = testTime.now();

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try {
                lockRow(other, "payment_attempt", "id", task);
                RecoveryPuller.PullResult result =
                        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> puller.pull("A", aliveAt));
                assertThat(result).isEqualTo(new RecoveryPuller.PullResult(1, false, false));
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }
    }

    @Test
    void failureInSecondBatchKeepsFirstAndReportsIt(CapturedOutput output) {
        for (int i = 0; i < 150; i++) {
            outage("O-" + i);
        }
        testTime.advance(Duration.ofSeconds(10));
        // 두 번째 묶음의 중간에서 실패해 그 묶음에서 이미 당긴 것도 함께 되돌아가는지 본다
        RecoveryTaskRepository failing = mock(RecoveryTaskRepository.class, AdditionalAnswers.delegatesTo(tasks));
        AtomicInteger locks = new AtomicInteger();
        doAnswer(invocation -> {
            if (locks.incrementAndGet() == 121) {
                throw new IllegalStateException("secret-message");
            }
            return tasks.lockPullTarget(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2));
        }).when(failing).lockPullTarget(anyLong(), any(), any());
        LocalDateTime now = utcAfter(Duration.ZERO);

        RecoveryPuller.PullResult result =
                new RecoveryPuller(failing, transactionManager, testTime.clock()).pull("A", testTime.now());

        assertThat(result).isEqualTo(new RecoveryPuller.PullResult(100, false, true));
        List<LocalDateTime> nextRuns = jdbcTemplate.queryForList(
                "SELECT next_run_at FROM recovery_task ORDER BY id", LocalDateTime.class);
        assertThat(nextRuns.subList(0, 100)).containsOnly(now);
        assertThat(nextRuns.subList(100, 150)).doesNotContain(now);
        assertThat(output.getAll()).contains("IllegalStateException").doesNotContain("secret-message");
    }

    @Test
    void staleClaimAfterPullIsDiscarded(CapturedOutput output) {
        Sending sending = prepareSending("O-1", "mock-approve");
        testTime.advance(Duration.ofSeconds(10));
        set(sending.attemptId(), "last_outcome = 'NO_RESPONSE'");
        ClaimedTask stale = claimer.claimNext(OWNER, "A", Set.of()).orElseThrow();
        set(sending.attemptId(), "next_run_at = ?", utcAfter(Duration.ofMinutes(5)));
        testTime.advance(Duration.ofSeconds(31));
        assertThat(puller.pull("A", testTime.now()).pulled()).isEqualTo(1);
        Map<String, Object> pulled = taskRow(sending.attemptId());
        reset(gateway);

        assertThat(authorizationHandler.apply(stale,
                new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE))).isEmpty();

        assertThat(taskRow(sending.attemptId())).isEqualTo(pulled);
        assertThat(output.getAll()).contains("reason=VERSION_CHANGED");
    }

    private static void lockRow(Connection connection, String table, String column, long value) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT id FROM " + table + " WHERE " + column + " = ? FOR UPDATE")) {
            lock.setLong(1, value);
            lock.executeQuery().close();
        }
    }

    /** 응답 없음으로 5분 뒤에 예약된 작업. */
    private long outage(String orderRef) {
        long attemptId = prepareSending(orderRef, "mock-approve").attemptId();
        markNoResponse(attemptId, Duration.ofMinutes(5));
        return attemptId;
    }

    private void markNoResponse(long attemptId, Duration dueIn) {
        set(attemptId, "last_outcome = 'NO_RESPONSE', retry_count = 1, next_run_at = ?, updated_at = ?",
                utcAfter(dueIn), utcAfter(Duration.ZERO));
    }

    private Sending prepareSendingAtB(String orderRef) {
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        Sending sending = prepareSending(orderRef, "mock-approve");
        routePolicies.restoreSeed();
        return sending;
    }

    /** 카드 승인 직후 포인트 예약을 풀어 보상 취소 전송 작업이 PENDING인 결제를 만든다. */
    private long pendingCompensationAttempt(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        testPoints.earn(1L, 30_000, testTime.now().plus(Duration.ofDays(30)));
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED' WHERE member_id = 1");
            jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 20000 WHERE member_id = 1");
            jdbcTemplate.update("UPDATE point_lot SET reserved = 0 WHERE member_id = 1");
            return result;
        }).when(gateway).authorize(any());
        paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))),
                "mock-approve"));
        reset(gateway);
        return jdbcTemplate.queryForObject("""
                SELECT attempt_id FROM recovery_task
                WHERE task_type = 'SEND_COMPENSATION_CANCEL' AND state = 'PENDING'""", Long.class);
    }

    private LocalDateTime utcAfter(Duration wait) {
        return utc(testTime.now().plus(wait));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private void set(long attemptId, String assignments, Object... args) {
        Object[] all = new Object[args.length + 1];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = attemptId;
        jdbcTemplate.update("UPDATE recovery_task SET " + assignments + " WHERE attempt_id = ?", all);
    }

    private LocalDateTime nextCheckAt(long attemptId) {
        return jdbcTemplate.queryForObject("SELECT next_check_at FROM payment_attempt WHERE id = ?",
                LocalDateTime.class, attemptId);
    }

    @Test
    void interruptedPullStopsBetweenBatches(CapturedOutput output) {
        for (int i = 0; i < 150; i++) {
            outage("O-" + i);
        }
        testTime.advance(Duration.ofSeconds(10));
        RecoveryTaskRepository interrupting =
                mock(RecoveryTaskRepository.class, AdditionalAnswers.delegatesTo(tasks));
        AtomicInteger locks = new AtomicInteger();
        doAnswer(invocation -> {
            // 첫 묶음의 마지막 작업에서 중단된다
            if (locks.incrementAndGet() == 100) {
                Thread.currentThread().interrupt();
            }
            return tasks.lockPullTarget(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2));
        }).when(interrupting).lockPullTarget(anyLong(), any(), any());

        RecoveryPuller.PullResult result;
        boolean interrupted;
        try {
            result = new RecoveryPuller(interrupting, transactionManager, testTime.clock())
                    .pull("A", testTime.now());
        } finally {
            interrupted = Thread.interrupted();
        }

        assertThat(interrupted).isTrue();
        assertThat(result).isEqualTo(new RecoveryPuller.PullResult(100, false, true));
        assertThat(locks.get()).isEqualTo(100);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE next_run_at = ?", utcAfter(Duration.ZERO)))
                .isEqualTo(100);
        assertThat(output.getAll()).doesNotContain("앞당기지 못했습니다");
    }
}
