package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 결제사별 선점과 정찰(설계 5.1, 5.3). */
@ExtendWith(OutputCaptureExtension.class)
class ProviderRecoveryTest extends RecoveryScenarios {

    private static final String OWNER = "provider-worker";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    DataSource dataSource;
    @Autowired
    CancelPreparation cancelPreparation;
    @Autowired
    PlatformTransactionManager transactionManager;

    private final ProviderHealth health = new ProviderHealth(Duration.ofSeconds(30));

    private Sending prepareSendingAtB(String orderRef) {
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        Sending sending = prepareSending(orderRef, "mock-approve");
        routePolicies.restoreSeed();
        return sending;
    }

    private LocalDateTime utcAfter(Duration wait) {
        return LocalDateTime.ofInstant(testTime.now().plus(wait), ZoneOffset.UTC);
    }

    private void set(long attemptId, String assignments, Object... args) {
        Object[] all = new Object[args.length + 1];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = attemptId;
        jdbcTemplate.update("UPDATE recovery_task SET " + assignments + " WHERE attempt_id = ?", all);
    }

    /** 응답 없음으로 재예약돼 실행 시각이 {@code dueIn} 뒤인 작업으로 바꾼다. */
    private void markNoResponse(long attemptId, Duration dueIn) {
        set(attemptId, "last_outcome = 'NO_RESPONSE', retry_count = 1, next_run_at = ?", utcAfter(dueIn));
        jdbcTemplate.update("UPDATE payment_attempt SET next_check_at = ? WHERE id = ?", utcAfter(dueIn),
                attemptId);
    }

    private Sending outage(String orderRef, Duration dueIn) {
        Sending sending = prepareSending(orderRef, "mock-approve");
        markNoResponse(sending.attemptId(), dueIn);
        return sending;
    }

    private void stubNoResponse() {
        stubInquiry(new InquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE));
    }

    private List<String> inquiredRequestIds() {
        ArgumentCaptor<InquiryRequest> captor = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, atLeast(0)).inquire(captor.capture());
        return captor.getAllValues().stream().map(InquiryRequest::merchantRequestId).toList();
    }

    private String merchantRequestId(Sending sending) {
        return sending.prepared().request().merchantRequestId();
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

    @Test
    void claimsOnlyItsOwnProvider() {
        Sending a = prepareSending("O-A", "mock-approve");
        authorizeAtGateway(a);
        Sending b = prepareSendingAtB("O-B");
        testTime.advance(Duration.ofSeconds(10));
        Map<String, Object> beforeB = taskRow(b.attemptId());

        // 결제사 이름은 바이트로 비교한다
        assertThat(claimer.claimNext(OWNER, "a", Set.of())).isEmpty();

        RecoveryWorker.RunReport report = worker.runOnce(OWNER, "A", health);

        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(1, false));
        assertThat(paymentStatus(a.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(b.attemptId())).isEqualTo(beforeB);
        assertThat(health.suspect()).isFalse();
    }

    @Test
    void lockedCandidatesDoNotHideLaterTasks() throws SQLException {
        for (int i = 0; i < 121; i++) {
            prepareSending("O-" + i, "mock-approve");
        }
        testTime.advance(Duration.ofMinutes(1));
        // 같은 시각과 다른 시각이 섞이게 해 다음 쪽의 두 경계 조건을 모두 지난다
        jdbcTemplate.update("UPDATE recovery_task SET next_run_at = TIMESTAMPADD(SECOND, -MOD(id, 3), ?)",
                utcAfter(Duration.ZERO));
        List<Long> ordered = jdbcTemplate.queryForList(
                "SELECT id FROM recovery_task ORDER BY next_run_at, id", Long.class);

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lock = other.prepareStatement(
                    "SELECT id FROM recovery_task WHERE id = ? FOR UPDATE")) {
                for (Long id : ordered.subList(0, 120)) {
                    lock.setLong(1, id);
                    lock.executeQuery().close();
                }
                assertThat(claimer.claimNext(OWNER, "A", Set.of()))
                        .hasValueSatisfying(claimed -> assertThat(claimed.taskId()).isEqualTo(ordered.get(120)));
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }
    }

    @Test
    void excludedTasksAreSkipped() {
        Sending first = prepareSending("O-1", "mock-approve");
        Sending second = prepareSending("O-2", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        set(first.attemptId(), "next_run_at = ?", utcAfter(Duration.ofSeconds(-2)));
        set(second.attemptId(), "next_run_at = ?", utcAfter(Duration.ofSeconds(-1)));
        long firstId = ((Number) taskRow(first.attemptId()).get("id")).longValue();
        long secondId = ((Number) taskRow(second.attemptId()).get("id")).longValue();

        assertThat(claimer.claimNext(OWNER, "A", Set.of(firstId, secondId))).isEmpty();
        assertThat(claimer.claimNext(OWNER, "A", Set.of(firstId)))
                .hasValueSatisfying(claimed -> assertThat(claimed.taskId()).isEqualTo(secondId));
    }

    @Test
    void claimDoesNotLockOtherRows() {
        Sending b = prepareSendingAtB("O-B");
        Sending a = prepareSending("O-A", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        TransactionTemplate claimTx = new TransactionTemplate(transactionManager);
        claimTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        claimTx.executeWithoutResult(status -> {
            assertThat(claimer.claimNext(OWNER, "A", Set.of())).isPresent();
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(false);
                try (Statement statement = other.createStatement()) {
                    statement.executeQuery("SELECT id FROM recovery_task WHERE attempt_id = " + b.attemptId()
                            + " FOR UPDATE NOWAIT").close();
                    statement.executeQuery("SELECT id FROM payment_attempt WHERE id = " + a.attemptId()
                            + " FOR UPDATE NOWAIT").close();
                } finally {
                    other.rollback();
                    other.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new AssertionError("선점이 다른 행을 잠갔습니다", e);
            }
        });
    }

    @Test
    void probesOneOverdueOutageTaskWhenSuspect() {
        Sending first = outage("O-1", Duration.ofSeconds(300));
        Sending earliest = outage("O-2", Duration.ofSeconds(100));
        Sending stalest = outage("O-3", Duration.ofSeconds(200));
        // next_run_at이 가장 이른 것(O-2)과 마지막 확인이 가장 오래된 것(O-3)을 다르게 놓는다
        set(first.attemptId(), "updated_at = ?", utcAfter(Duration.ofSeconds(-10)));
        set(earliest.attemptId(), "updated_at = ?", utcAfter(Duration.ofSeconds(-20)));
        set(stalest.attemptId(), "updated_at = ?", utcAfter(Duration.ofSeconds(-30)));
        stubNoResponse();

        RecoveryWorker.RunReport report = worker.runOnce(OWNER, "A", health);

        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(1, false));
        assertThat(inquiredRequestIds()).containsExactly(merchantRequestId(stalest));
    }

    @Test
    void lockedProbeCandidatesDoNotHideLaterTasks() throws SQLException {
        for (int i = 0; i < 121; i++) {
            outage("O-" + i, Duration.ofHours(1));
        }
        // 같은 시각과 다른 시각이 섞이게 해 다음 쪽의 두 경계 조건을 모두 지난다
        jdbcTemplate.update("UPDATE recovery_task SET updated_at = TIMESTAMPADD(SECOND, -MOD(id, 3), ?)",
                utcAfter(Duration.ZERO));
        List<Long> ordered = jdbcTemplate.queryForList(
                "SELECT id FROM recovery_task ORDER BY updated_at, id", Long.class);

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lock = other.prepareStatement(
                    "SELECT id FROM recovery_task WHERE id = ? FOR UPDATE")) {
                for (Long id : ordered.subList(0, 120)) {
                    lock.setLong(1, id);
                    lock.executeQuery().close();
                }
                assertThat(claimer.claimProbe(OWNER, "A"))
                        .hasValueSatisfying(claimed -> assertThat(claimed.taskId()).isEqualTo(ordered.get(120)));
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }
    }

    @Test
    void probeDoesNotTakeTaskThatBecameDueAfterTheDueClaim() {
        Sending s = outage("O-1", Duration.ofSeconds(1));
        Map<String, Object> before = taskRow(s.attemptId());
        assertThat(claimer.claimNext(OWNER, "A", Set.of())).isEmpty();

        // 두 선점 사이에 실행 시각이 된다
        testTime.advance(Duration.ofSeconds(1));

        assertThat(claimer.claimProbe(OWNER, "A")).isEmpty();
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(claimer.claimNext(OWNER, "A", Set.of())).isPresent();
    }

    @Test
    void dueCompensationCancelIsSentByTheProviderRun() {
        long attemptId = pendingCompensationAttempt("O-SEND");
        testTime.advance(Duration.ofSeconds(1));

        RecoveryWorker.RunReport report = worker.runOnce(OWNER, "A", health);

        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(1, false));
        verify(gateway, times(1)).cancel(any());
        assertThat(attemptStatus(attemptId)).isEqualTo("SUCCEEDED");
        assertThat(taskRow(attemptId).get("state")).isEqualTo("DONE");
        assertThat(health.suspect()).isFalse();
    }

    @Test
    void failedProbeLeavesScheduleUntouched() {
        Sending s = outage("O-1", Duration.ofSeconds(100));
        stubNoResponse();
        testTime.advance(Duration.ofSeconds(5));
        Map<String, Object> before = taskRow(s.attemptId());
        LocalDateTime nextCheckAt = nextCheckAt(s.attemptId());

        worker.runOnce(OWNER, "A", health);

        verify(gateway).inquire(any());
        Map<String, Object> after = taskRow(s.attemptId());
        for (String column : List.of("state", "retry_count", "next_run_at", "last_outcome",
                "apply_failure_count")) {
            assertThat(after.get(column)).as(column).isEqualTo(before.get(column));
        }
        assertThat(nextCheckAt(s.attemptId())).isEqualTo(nextCheckAt);
        assertThat(after.get("lease_owner")).isNull();
        assertThat(after.get("lease_until")).isNull();
        assertThat(after.get("updated_at")).isEqualTo(utcAfter(Duration.ZERO));
        assertThat(health.suspect()).isTrue();
    }

    @Test
    void cancellationProbeFollowsTheSameRules() {
        long paymentId = paidPayment("O-1");
        long attemptId = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "C-1", paymentId))
                .cancelAttemptId();
        markNoResponse(attemptId, Duration.ofSeconds(100));
        doReturn(new CancellationInquiryResult.Failed("RESPONSE_TIMEOUT", InquiryFailure.NO_RESPONSE))
                .when(gateway).inquireCancellation(any());
        Map<String, Object> before = taskRow(attemptId);

        assertThat(worker.runOnce(OWNER, "A", health).claimed()).isEqualTo(1);

        verify(gateway).inquireCancellation(any());
        Map<String, Object> after = taskRow(attemptId);
        assertThat(after.get("retry_count")).isEqualTo(before.get("retry_count"));
        assertThat(after.get("next_run_at")).isEqualTo(before.get("next_run_at"));
        assertThat(after.get("lease_owner")).isNull();
        assertThat(health.suspect()).isTrue();
    }

    private LocalDateTime nextCheckAt(long attemptId) {
        return jdbcTemplate.queryForObject("SELECT next_check_at FROM payment_attempt WHERE id = ?",
                LocalDateTime.class, attemptId);
    }

    @Test
    void answeredProbeIsAppliedNormally() {
        Sending s = outage("O-1", Duration.ofSeconds(100));
        authorizeAtGateway(s);

        worker.runOnce(OWNER, "A", health);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(health.suspect()).isFalse();
    }

    @Test
    void untrustedProbeAnswerIsRescheduledNormally() {
        Sending first = outage("O-1", Duration.ofSeconds(100));
        Sending second = outage("O-2", Duration.ofSeconds(200));
        stubInquiry(new InquiryResult.Failed("MALFORMED_BODY"));

        worker.runOnce(OWNER, "A", health);

        Map<String, Object> task = taskRow(first.attemptId());
        assertThat(task.get("last_outcome")).isEqualTo("INQUIRY_FAILED");
        assertThat(task.get("retry_count")).isEqualTo(2);

        testTime.advance(Duration.ofSeconds(30));
        // 두 작업은 updated_at이 같아 ID가 작은 첫 작업이 앞선다. 정찰 대상에 남아 있으면 첫 작업이 다시 뽑힌다
        set(first.attemptId(), "next_run_at = ?", utcAfter(Duration.ofSeconds(60)));
        worker.runOnce(OWNER, "A", health);

        assertThat(inquiredRequestIds()).containsExactly(merchantRequestId(first), merchantRequestId(second));
    }

    @Test
    void doesNotProbeWhenDueTaskExistsOrIntervalNotPassedOrAlive() {
        outage("O-1", Duration.ofHours(1));
        Sending due = prepareSending("O-2", "mock-approve");
        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(new InquiryResult.Failed("MALFORMED_BODY"));

        worker.runOnce(OWNER, "A", health);
        assertThat(inquiredRequestIds()).containsExactly(merchantRequestId(due));
        set(due.attemptId(), "next_run_at = ?", utcAfter(Duration.ofHours(1)));

        testTime.advance(Duration.ofMillis(29_999));
        worker.runOnce(OWNER, "A", health);
        verify(gateway, times(1)).inquire(any());

        ProviderHealth alive = new ProviderHealth(Duration.ofSeconds(30));
        alive.circuitClosed(testTime.now());
        worker.runOnce(OWNER, "A", alive);
        verify(gateway, times(1)).inquire(any());

        testTime.advance(Duration.ofMillis(1));
        worker.runOnce(OWNER, "A", health);
        verify(gateway, times(2)).inquire(any());
    }

    @Test
    void doesNotProbeOtherTasks() {
        long compensation = pendingCompensationAttempt("O-SEND");
        markNoResponse(compensation, Duration.ofSeconds(1));
        int index = 0;
        for (String outcome : new String[] {null, "NOT_FOUND", "INQUIRY_FAILED", "AMOUNT_MISMATCH"}) {
            Sending other = outage("O-" + index++, Duration.ofSeconds(100));
            set(other.attemptId(), "last_outcome = ?", outcome);
        }
        Sending failedApply = outage("O-FAIL", Duration.ofSeconds(100));
        set(failedApply.attemptId(), "apply_failure_count = 1");
        Sending leased = outage("O-LEASE", Duration.ofSeconds(100));
        set(leased.attemptId(), "lease_owner = 'other', lease_until = ?", utcAfter(Duration.ofSeconds(30)));
        Sending parked = outage("O-PARK", Duration.ofSeconds(100));
        set(parked.attemptId(), "state = 'PARKED', parked_at = ?", utcAfter(Duration.ZERO));
        Sending b = prepareSendingAtB("O-B");
        markNoResponse(b.attemptId(), Duration.ofSeconds(100));

        RecoveryWorker.RunReport report = worker.runOnce(OWNER, "A", health);

        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(0, false));
        verify(gateway, never()).inquire(any());
        verify(gateway, never()).inquireCancellation(any());
        verify(gateway, never()).cancel(any());
        assertThat(claimer.claimProbe(OWNER, "a")).isEmpty();
    }

    @Test
    void nothingOverdueMeansNoCallAndNoLog(CapturedOutput output) {
        Sending notDue = prepareSending("O-1", "mock-approve");
        set(notDue.attemptId(), "next_run_at = ?", utcAfter(Duration.ofHours(1)));
        int before = output.getAll().length();

        for (int i = 0; i < 3; i++) {
            assertThat(worker.runOnce(OWNER, "A", health)).isEqualTo(new RecoveryWorker.RunReport(0, false));
            testTime.advance(Duration.ofSeconds(30));
        }

        verify(gateway, never()).inquire(any());
        assertThat(output.getAll().substring(before)).doesNotContain("복구", "ERROR", "WARN");
    }

    @Test
    void probeRecordsThirtyMinuteAlertOnce(CapturedOutput output) {
        Sending s = prepareSending("O-1", "mock-approve");
        testTime.advance(Duration.ofMinutes(31));
        markNoResponse(s.attemptId(), Duration.ofHours(1));
        stubNoResponse();

        worker.runOnce(OWNER, "A", health);
        testTime.advance(Duration.ofSeconds(30));
        worker.runOnce(OWNER, "A", health);

        verify(gateway, times(2)).inquire(any());
        assertThat(taskRow(s.attemptId()).get("alerted_at")).isNotNull();
        assertThat(output.getAll()).containsOnlyOnce("승인 결과가 장기 미확정입니다");
    }

    @Test
    void skippedCompensationSendDoesNotDelayProbe() {
        long compensation = pendingCompensationAttempt("O-SEND");
        // SENDING이 아니면 전송 직전 검사에서 걸려 보내지 않는다
        jdbcTemplate.update("UPDATE payment_attempt SET status = 'UNKNOWN', next_check_at = ? WHERE id = ?",
                utcAfter(Duration.ZERO), compensation);
        Sending s = outage("O-1", Duration.ofHours(1));
        stubNoResponse();

        assertThat(worker.runOnce(OWNER, "A", health).claimed()).isEqualTo(1);
        verify(gateway, never()).cancel(any());
        verify(gateway, never()).inquire(any());

        worker.runOnce(OWNER, "A", health);

        assertThat(inquiredRequestIds()).containsExactly(merchantRequestId(s));
    }

    @Test
    void interruptedRunClaimsNoMoreTasks() {
        Sending first = prepareSending("O-1", "mock-approve");
        Sending second = prepareSending("O-2", "mock-approve");
        testTime.advance(Duration.ofMinutes(1));
        set(first.attemptId(), "next_run_at = ?", utcAfter(Duration.ofSeconds(-2)));
        set(second.attemptId(), "next_run_at = ?", utcAfter(Duration.ofSeconds(-1)));
        Map<String, Object> before = taskRow(second.attemptId());
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return new InquiryResult.NotFound();
        }).when(gateway).inquire(any());

        RecoveryWorker.RunReport report;
        boolean interrupted;
        try {
            report = worker.runOnce(OWNER, "A", health);
        } finally {
            // 뒤의 DB 조회와 테스트를 위해 플래그를 지운다
            interrupted = Thread.interrupted();
        }

        assertThat(interrupted).isTrue();
        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(1, false));
        assertThat(inquiredRequestIds()).containsExactly(merchantRequestId(first));
        assertThat(taskRow(second.attemptId())).isEqualTo(before);
    }

    @Test
    void interruptedRunDoesNotProbe() {
        Sending s = outage("O-1", Duration.ofSeconds(100));
        Map<String, Object> before = taskRow(s.attemptId());
        stubNoResponse();

        RecoveryWorker.RunReport report;
        Thread.currentThread().interrupt();
        try {
            report = worker.runOnce(OWNER, "A", health);
        } finally {
            Thread.interrupted();
        }

        assertThat(report).isEqualTo(new RecoveryWorker.RunReport(0, false));
        verify(gateway, never()).inquire(any());
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
    }
}
