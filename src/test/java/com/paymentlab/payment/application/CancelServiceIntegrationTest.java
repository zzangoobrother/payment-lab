package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentCancelRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class CancelServiceIntegrationTest extends RecoveryScenarios {

    /** 동기화 대기 상한. 이 시간 안에 조건이 안 맞으면 테스트가 실패하며 래치는 finally에서 풀린다. */
    private static final long WAIT_SECONDS = 20;
    /** 앱의 결제사 read timeout(2초)을 넘기는 지연. */
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

    @Autowired
    CancelService cancelService;
    @MockitoSpyBean
    CancelPreparation cancelPreparation;
    @MockitoSpyBean
    CancelCompletion cancelCompletion;
    @MockitoSpyBean
    CancelHooks hooks;
    @MockitoSpyBean
    PaymentQuery query;
    @MockitoSpyBean
    RecoveryScheduling recoveryScheduling;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    RecoveryWorker recoveryWorker;
    @Autowired
    CancelFinalizer finalizer;
    @Autowired
    PaymentRepository payments;
    @Autowired
    PaymentLegRepository legs;
    @Autowired
    PaymentAttemptRepository attempts;
    @Autowired
    PaymentCancelRepository cancels;

    private CancelOutcome cancel(String key, long paymentId) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId));
    }

    private List<Map<String, Object>> cancelAttempts(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT a.* FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL' ORDER BY a.attempt_no""", paymentId);
    }

    private long cancelAttemptId(long paymentId) {
        return ((Number) cancelAttempts(paymentId).getLast().get("id")).longValue();
    }

    private long cancelEntries(long paymentId) {
        return count("""
                SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = 'CANCEL'""", paymentId);
    }

    private long cancelIdempotencyRows() {
        return count("SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'");
    }

    private void forcePaymentStatus(long paymentId, String status) {
        jdbcTemplate.update("UPDATE payment SET status = ? WHERE id = ?", status, paymentId);
    }

    // ---------- 기본 흐름 ----------

    @Test
    void cancelPaidPaymentIsCanceled() {
        long paymentId = paidPayment("O-6001");

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(outcome.view().status().name()).isEqualTo("CANCELED");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(count("SELECT canceled_amount FROM payment_leg WHERE payment_id = ?", paymentId))
                .isEqualTo(AMOUNT);
        long attemptId = cancelAttemptId(paymentId);
        assertThat(attemptStatus(attemptId)).isEqualTo("SUCCEEDED");
        Map<String, Object> entry = jdbcTemplate.queryForMap(
                "SELECT * FROM payment_entry WHERE action = 'CANCEL' AND attempt_id = ?", attemptId);
        assertThat(((Number) entry.get("amount")).longValue()).isEqualTo(AMOUNT);
        assertThat((String) entry.get("source_ref")).startsWith("CANCEL:A:");
        Map<String, Object> task = jdbcTemplate.queryForMap(
                "SELECT * FROM recovery_task WHERE attempt_id = ? AND task_type = ?", attemptId,
                RecoveryTask.INQUIRE_CANCELLATION);
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void netAmountOfCanceledPaymentIsZero() {
        long paymentId = paidPayment("O-6002");

        cancel("c-1", paymentId);

        long net = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN e.action = 'AUTHORIZE' THEN e.amount ELSE 0 END), 0)
                     - COALESCE(SUM(CASE WHEN e.action = 'CANCEL' THEN e.amount ELSE 0 END), 0)
                FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id WHERE l.payment_id = ?""",
                Long.class, paymentId);
        assertThat(net).isZero();
    }

    @Test
    void rejectedCancelRestoresPaid() {
        long paymentId = paidPayment("O-6003");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId)).isEqualTo("APPROVED");
        long attemptId = cancelAttemptId(paymentId);
        assertThat(attemptStatus(attemptId)).isEqualTo("REJECTED");
        assertThat(cancelEntries(paymentId)).isZero();
        assertThat(taskRow(attemptId).get("state")).isEqualTo("DONE");
    }

    @Test
    void retryAfterRejectCreatesSecondAttempt() {
        long paymentId = paidPayment("O-6004");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        cancel("c-1", paymentId);

        CancelOutcome retry = cancel("c-2", paymentId);

        assertThat(retry.kind()).isEqualTo(CancelResultKind.CANCELED);
        List<Map<String, Object>> attempts = cancelAttempts(paymentId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("attempt_no")).isEqualTo(1);
        assertThat(attempts.get(1).get("attempt_no")).isEqualTo(2);
        assertThat(attempts.get(1).get("status")).isEqualTo("SUCCEEDED");
    }

    @Test
    void unknownCancelStaysCanceling() {
        long paymentId = paidPayment("O-6005");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId)).isEqualTo("CANCELING");
        long attemptId = cancelAttemptId(paymentId);
        assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");
        Instant expected = testTime.now().plusSeconds(5);
        Map<String, Object> attempt = jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?",
                attemptId);
        Map<String, Object> task = taskRow(attemptId);
        assertThat(toInstant(attempt.get("next_check_at"))).isEqualTo(expected);
        assertThat(toInstant(task.get("next_run_at"))).isEqualTo(expected);
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(cancelEntries(paymentId)).isZero();
    }

    private static Instant toInstant(Object value) {
        // DATETIME(6)은 UTC로 저장된다(hibernate.jdbc.time_zone=UTC, connectionTimeZone=UTC)
        return ((java.time.LocalDateTime) value).toInstant(java.time.ZoneOffset.UTC);
    }

    @Test
    void cancelAmountMismatchStaysCanceling(CapturedOutput output) {
        long canceledMismatch = paidPayment("O-6006");
        long rejectedMismatch = paidPayment("O-6007");
        PreparedCancel first = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "c-1", canceledMismatch));
        PreparedCancel second = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "c-2", rejectedMismatch));

        cancelCompletion.applyResult(first.cancelAttemptId(), new CancelResult.Canceled("cx-secret", Money.won(1)));
        cancelCompletion.applyResult(second.cancelAttemptId(), new CancelResult.Rejected("rj-secret", Money.won(1)));

        for (long paymentId : new long[] {canceledMismatch, rejectedMismatch}) {
            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
            assertThat(legStatus(paymentId)).isEqualTo("CANCELING");
            assertThat(attemptStatus(cancelAttemptId(paymentId))).isEqualTo("UNKNOWN");
            assertThat(cancelEntries(paymentId)).isZero();
            assertThat(taskRow(cancelAttemptId(paymentId)).get("state")).isEqualTo("PENDING");
        }
        // 지역 이름이 아니라 메시지 문구로 센다. 금액·외부 ID는 로그에 없어야 한다
        assertThat(output.getAll().split("취소 금액 불일치", -1).length - 1).isEqualTo(2);
        assertThat(output.getAll()).doesNotContain("cx-secret").doesNotContain("rj-secret");
    }

    /** TX1 뒤 요청 스레드가 지연되는 동안 작업이 PARKED가 된 상황을 만든다(실제 격리 경로는 RecoveryParkingTest가 검증한다). */
    private void parkPendingTaskDuringGatewayCall(java.util.concurrent.atomic.AtomicReference<Map<String, Object>> parked) {
        doAnswer(invocation -> {
            jdbcTemplate.update("""
                    UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                        last_failure = 'APPLY_ROLLBACK' WHERE state = 'PENDING'""");
            parked.set(jdbcTemplate.queryForMap("SELECT * FROM recovery_task WHERE state = 'PARKED'"));
            return invocation.callRealMethod();
        }).when(gateway).cancel(any());
    }

    @Test
    void lateTx2SuccessCompletesParkedTask() {
        long paymentId = paidPayment("O-6030");
        parkPendingTaskDuringGatewayCall(new java.util.concurrent.atomic.AtomicReference<>());

        CancelOutcome outcome = cancel("c-1", paymentId);

        // 확정 결과의 응답(200)이고 CANCEL 원장 1건이 남는다
        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancelEntries(paymentId)).isEqualTo(1);
        Map<String, Object> task = taskRow(cancelAttemptId(paymentId));
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        // 격리 이력은 남는다
        assertThat(task.get("parked_at")).isNotNull();
        assertThat(task.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
    }

    @Test
    void lateTx2UnknownKeepsParked() {
        long paymentId = paidPayment("O-6031");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> parked =
                new java.util.concurrent.atomic.AtomicReference<>();
        parkPendingTaskDuringGatewayCall(parked);

        CancelOutcome outcome = cancel("c-1", paymentId);

        // 미확정 응답(202)이고 Attempt는 UNKNOWN + next_check_at, 작업은 PARKED 그대로다
        assertThat(outcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        long attemptId = cancelAttemptId(paymentId);
        assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?", attemptId)
                .get("next_check_at")).isNotNull();
        assertThat(cancelEntries(paymentId)).isZero();
        assertThat(taskRow(attemptId)).isEqualTo(parked.get());
        assertThat(parked.get().get("state")).isEqualTo("PARKED");
    }

    private void parkTaskOf(long attemptId) {
        assertThat(jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                    last_failure = 'APPLY_ROLLBACK' WHERE attempt_id = ? AND state = 'PENDING'""", attemptId))
                .isEqualTo(1);
    }

    /** Payment·Leg·Attempt·작업·원장 행 전체. 무변경 비교용이다. */
    private List<List<Map<String, Object>>> snapshot() {
        return java.util.stream.Stream.of("payment", "payment_leg", "payment_attempt", "recovery_task",
                        "payment_entry")
                .map(table -> jdbcTemplate.queryForList("SELECT * FROM " + table + " ORDER BY id"))
                .toList();
    }

    private void assertLateTx2OnDoneTaskChangesNothing(boolean unknown) {
        long paymentId = paidPayment(unknown ? "O-6041" : "O-6040");
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        CancelResult result = unknown ? new CancelResult.Unknown("timeout") : gateway.cancel(prepared.request());
        // 작업만 DONE이고 Attempt는 SENDING인 예외 상황
        assertThat(jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'DONE'
                WHERE attempt_id = ? AND task_type = ? AND state = 'PENDING'""", prepared.cancelAttemptId(),
                RecoveryTask.INQUIRE_CANCELLATION)).isEqualTo(1);
        assertThat(attemptStatus(prepared.cancelAttemptId())).isEqualTo("SENDING");
        var before = snapshot();

        var applied = cancelCompletion.applyResult(prepared.cancelAttemptId(), result);

        assertThat(applied).isEmpty();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
    }

    @Test
    void lateTx2OnDoneTaskChangesNothing() {
        assertLateTx2OnDoneTaskChangesNothing(false);
    }

    @Test
    void lateUnknownTx2OnDoneTaskChangesNothing() {
        assertLateTx2OnDoneTaskChangesNothing(true);
    }

    @Test
    void lateTx2RejectedCompletesParkedTask() {
        long paymentId = paidPayment("O-6042");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        CancelResult result = gateway.cancel(prepared.request());
        assertThat(result).isInstanceOf(CancelResult.Rejected.class);
        parkTaskOf(prepared.cancelAttemptId());

        var applied = cancelCompletion.applyResult(prepared.cancelAttemptId(), result);

        assertThat(applied).contains(CancelResultKind.REJECTED);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId)).isEqualTo("APPROVED");
        assertThat(attemptStatus(prepared.cancelAttemptId())).isEqualTo("REJECTED");
        assertThat(cancelEntries(paymentId)).isZero();
        Map<String, Object> task = taskRow(prepared.cancelAttemptId());
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("parked_at")).isNotNull();
        assertThat(task.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
    }

    private void assertAmountMismatchKeepsParked(String orderRef, CancelResult mismatch, CapturedOutput output) {
        long paymentId = paidPayment(orderRef);
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "c-" + orderRef, paymentId));
        long attemptId = prepared.cancelAttemptId();
        parkTaskOf(attemptId);
        Map<String, Object> taskBefore = taskRow(attemptId);
        int logOffset = output.getAll().length();

        var applied = cancelCompletion.applyResult(attemptId, mismatch);

        assertThat(applied).contains(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");
        assertThat(toInstant(jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?", attemptId)
                .get("next_check_at"))).isEqualTo(testTime.now().plusSeconds(5));
        assertThat(cancelEntries(paymentId)).isZero();
        assertThat(taskRow(attemptId)).isEqualTo(taskBefore);
        assertThat(taskBefore.get("state")).isEqualTo("PARKED");
        String newLog = output.getAll().substring(logOffset);
        assertThat(newLog.split("취소 금액 불일치", -1).length - 1).isEqualTo(1);
    }

    @Test
    void lateTx2CanceledAmountMismatchKeepsParked(CapturedOutput output) {
        assertAmountMismatchKeepsParked("O-6043", new CancelResult.Canceled("cx-secret", Money.won(1)), output);
    }

    @Test
    void lateTx2RejectedAmountMismatchKeepsParked(CapturedOutput output) {
        assertAmountMismatchKeepsParked("O-6044", new CancelResult.Rejected("rj-secret", Money.won(1)), output);
    }

    @Test
    void tx2FailureLeavesSending() {
        long paymentId = paidPayment("O-6008");
        doThrow(new IllegalStateException("TX2 실패 주입")).when(cancelCompletion).applyResult(anyLong(), any());

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        long attemptId = cancelAttemptId(paymentId);
        assertThat(attemptStatus(attemptId)).isEqualTo("SENDING");
        assertThat(taskRow(attemptId).get("state")).isEqualTo("PENDING");
    }

    // ---------- 상태 판정 ----------

    @Test
    void nonPaidPaymentIsNotCancelable() {
        long processing = prepareSending("O-6010", "mock-approve").paymentId();
        long unknown = prepareSending("O-6011", "mock-approve").paymentId();
        forcePaymentStatus(unknown, "UNKNOWN");
        long failed = prepareSending("O-6012", "mock-approve").paymentId();
        forcePaymentStatus(failed, "FAILED");

        for (long paymentId : new long[] {processing, unknown, failed}) {
            assertThatThrownBy(() -> cancel("c-" + paymentId, paymentId))
                    .isInstanceOfSatisfying(PaymentException.class,
                            e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PAYMENT_NOT_CANCELABLE));
            assertThat(cancelAttempts(paymentId)).isEmpty();
        }
        assertThat(cancelIdempotencyRows()).isZero();
    }

    @Test
    void cancelingPaymentReturnsInProgressWithoutNewAttempt() {
        long paymentId = paidPayment("O-6013");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);
        cancel("c-1", paymentId);

        CancelOutcome second = cancel("c-2", paymentId);

        assertThat(second.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        // 새 키의 멱등 행은 관찰한 취소 건을 가리킨다
        assertThat(linkedCancelId("c-2")).isEqualTo(cancelId(paymentId));
    }

    @Test
    void canceledPaymentReturnsCanceledWithoutNewAttempt() {
        long paymentId = paidPayment("O-6014");
        cancel("c-1", paymentId);

        CancelOutcome second = cancel("c-2", paymentId);

        assertThat(second.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void sameKeyReplaysCurrentState() {
        // CANCELED
        long canceled = paidPayment("O-6015");
        cancel("c-a", canceled);
        assertThat(cancel("c-a", canceled).kind()).isEqualTo(CancelResultKind.CANCELED);

        // CANCELING
        long canceling = paidPayment("O-6016");
        mockGateway.armCancellationFault(authorizationExtTxId(canceling), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);
        cancel("c-b", canceling);
        assertThat(cancel("c-b", canceling).kind()).isEqualTo(CancelResultKind.IN_PROGRESS);

        // 거절 뒤 PAID
        long rejected = paidPayment("O-6017");
        mockGateway.armCancellationFault(authorizationExtTxId(rejected), "REJECT", 0);
        cancel("c-c", rejected);
        assertThat(cancel("c-c", rejected).kind()).isEqualTo(CancelResultKind.REJECTED);

        // 재생은 결제사를 부르지 않는다: 최초 호출 3번뿐
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(3);
        assertThat(cancelAttempts(rejected)).hasSize(1);
    }

    @Test
    void sameKeyDifferentPaymentIsReused() {
        long first = paidPayment("O-6018");
        long second = paidPayment("O-6019");
        cancel("c-1", first);

        assertThatThrownBy(() -> cancel("c-1", second))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));
        assertThat(paymentStatus(second)).isEqualTo("PAID");
        assertThat(cancelAttempts(second)).isEmpty();
    }

    // ---------- 동시성 ----------

    @Test
    void concurrentCancelWhileCallInFlight() throws Exception {
        long paymentId = paidPayment("O-6020");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("해제 대기 시간 초과");
            }
            return invocation.callRealMethod();
        }).when(gateway).cancel(any(CancellationRequest.class));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CancelOutcome> a = executor.submit(() -> cancel("c-A", paymentId));
            // A의 TX1은 호출 전에 커밋됐다
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");

            CancelOutcome b = cancel("c-B", paymentId);

            assertThat(b.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            release.countDown();
            assertThat(a.get(WAIT_SECONDS, TimeUnit.SECONDS).kind()).isEqualTo(CancelResultKind.CANCELED);
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void concurrentCancelAfterHoldIsInProgress() {
        long paymentId = paidPayment("O-6021");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "HOLD", 0);
        String cancelRequestId = null;
        boolean released = false;
        try {
            CancelOutcome a = cancel("c-A", paymentId);
            cancelRequestId = jdbcTemplate.queryForObject(
                    "SELECT merchant_request_id FROM payment_attempt WHERE id = ?", String.class,
                    cancelAttemptId(paymentId));

            CancelOutcome b = cancel("c-B", paymentId);

            assertThat(a.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            assertThat(b.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            assertThat(cancelAttempts(paymentId)).hasSize(1);
            assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);

            // 결제사가 보류를 풀면 복구 작업자가 조회로 CANCELED를 확정한다
            mockGateway.releaseCancellation(cancelRequestId);
            released = true;
            testTime.advance(Duration.ofSeconds(10));
            recoveryWorker.runOnce("worker-cancel");

            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
            assertThat(legStatus(paymentId)).isEqualTo("CANCELED");
            assertThat(attemptStatus(cancelAttemptId(paymentId))).isEqualTo("SUCCEEDED");
            assertThat(cancelEntries(paymentId)).isEqualTo(1);
            assertThat(taskRow(cancelAttemptId(paymentId)).get("state")).isEqualTo("DONE");
        } finally {
            if (!released && cancelRequestId != null) {
                mockGateway.releaseCancellation(cancelRequestId);
            }
        }
    }

    @Test
    void staleChannelReadDoesNotHideCanceling() throws Exception {
        long paymentId = paidPayment("O-6022");
        CountDownLatch bPaused = new CountDownLatch(1);
        CountDownLatch bResume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                bPaused.countDown();
                if (!bResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterOwnerRead(anyLong());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("해제 대기 시간 초과");
            }
            return invocation.callRealMethod();
        }).when(gateway).cancel(any(CancellationRequest.class));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // B가 소유자를 읽은 직후 멈춘다
            Future<CancelOutcome> b = executor.submit(() -> cancel("c-B", paymentId));
            assertThat(bPaused.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            // A의 TX1이 커밋된 뒤 호출 중에 멈춘다
            Future<CancelOutcome> a = executor.submit(() -> cancel("c-A", paymentId));
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            bResume.countDown();

            CancelOutcome bOutcome = b.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(bOutcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            assertThat(cancelAttempts(paymentId)).hasSize(1);
            release.countDown();
            assertThat(a.get(WAIT_SECONDS, TimeUnit.SECONDS).kind()).isEqualTo(CancelResultKind.CANCELED);
        } finally {
            bResume.countDown();
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void staleChannelReadDoesNotHideCanceled() throws Exception {
        long paymentId = paidPayment("O-6023");
        CountDownLatch bPaused = new CountDownLatch(1);
        CountDownLatch bResume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                bPaused.countDown();
                if (!bResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterOwnerRead(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CancelOutcome> b = executor.submit(() -> cancel("c-B", paymentId));
            assertThat(bPaused.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            // A가 CANCELED까지 커밋한 뒤 B가 재개한다
            assertThat(cancel("c-A", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

            bResume.countDown();

            assertThat(b.get(WAIT_SECONDS, TimeUnit.SECONDS).kind()).isEqualTo(CancelResultKind.CANCELED);
        } finally {
            bResume.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    @Test
    void rejectedResponseIsNotChangedByLaterCancel() throws Exception {
        long paymentId = paidPayment("O-6030");
        String extTxId = authorizationExtTxId(paymentId);
        mockGateway.armCancellationFault(extTxId, "REJECT", 0);
        CountDownLatch aAtView = new CountDownLatch(1);
        CountDownLatch aResume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        // 준비(결제 생성)가 끝난 뒤에 건다: 이후 첫 view 조회는 A의 TX2 커밋 직후의 조회다
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                aAtView.countDown();
                if (!aResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return invocation.callRealMethod();
        }).when(query).view(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CancelOutcome> a = executor.submit(() -> cancel("c-A", paymentId));
            // A의 거절 TX2가 커밋됐고 응답을 만들기 직전이다
            assertThat(aAtView.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
            // B(새 키)가 새 취소를 시작해 호출 중(미확정)으로 남긴다
            mockGateway.armCancellationFault(extTxId, "DELAY_AFTER_SAVE", OVER_READ_TIMEOUT_MILLIS);
            CancelOutcome b = cancel("c-B", paymentId);
            assertThat(b.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");

            aResume.countDown();

            // A는 자신의 결과(거절)를 받는다. 현재 상태(CANCELING)로 정하면 IN_PROGRESS가 된다
            assertThat(a.get(WAIT_SECONDS, TimeUnit.SECONDS).kind()).isEqualTo(CancelResultKind.REJECTED);
        } finally {
            aResume.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelAttempts(paymentId)).hasSize(2);
    }

    /**
     * A가 호출 중일 때 새 키 B가 CANCELING을 읽고 TX1을 커밋한 뒤, 응답을 만들기 전에 멈춘다.
     * A가 끝까지 마친 다음 B를 재개해 B의 응답이 잠금 시점의 상태(202, CANCELING)인지 본다.
     */
    private void assertSecondRequestKeepsLockTimeState(boolean firstRejected) throws Exception {
        long paymentId = paidPayment(firstRejected ? "O-6040" : "O-6041");
        if (firstRejected) {
            mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        }
        CountDownLatch aInCall = new CountDownLatch(1);
        CountDownLatch aRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            aInCall.countDown();
            if (!aRelease.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("해제 대기 시간 초과");
            }
            return invocation.callRealMethod();
        }).when(gateway).cancel(any(CancellationRequest.class));
        CountDownLatch bPrepared = new CountDownLatch(1);
        CountDownLatch bResume = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        // 첫 호출은 A, 두 번째 호출이 B다. B는 prepare가 반환된(TX1 커밋된) 직후에 멈춘다
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) {
                bPrepared.countDown();
                if (!bResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterPrepare(anyLong());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<CancelOutcome> a = executor.submit(() -> cancel("c-A", paymentId));
            assertThat(aInCall.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            Future<CancelOutcome> b = executor.submit(() -> cancel("c-B", paymentId));
            assertThat(bPrepared.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            aRelease.countDown();
            CancelResultKind aKind = a.get(WAIT_SECONDS, TimeUnit.SECONDS).kind();
            assertThat(aKind).isEqualTo(firstRejected ? CancelResultKind.REJECTED : CancelResultKind.CANCELED);
            assertThat(paymentStatus(paymentId)).isEqualTo(firstRejected ? "PAID" : "CANCELED");

            bResume.countDown();
            CancelOutcome bOutcome = b.get(WAIT_SECONDS, TimeUnit.SECONDS);

            // 잠금을 얻은 시점의 상태: 202, 본문의 Payment와 Leg 모두 CANCELING
            assertThat(bOutcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            assertThat(bOutcome.view().status().name()).isEqualTo("CANCELING");
            assertThat(bOutcome.view().legs()).extracting(leg -> leg.status().name()).containsExactly("CANCELING");
        } finally {
            bResume.countDown();
            aRelease.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        // 같은 키 재생은 현재 상태를 따른다
        assertThat(cancel("c-B", paymentId).kind())
                .isEqualTo(firstRejected ? CancelResultKind.REJECTED : CancelResultKind.CANCELED);
    }

    @Test
    void concurrentCancelKeeps202WhenFirstRejectsBeforeSecondView() throws Exception {
        assertSecondRequestKeepsLockTimeState(true);
    }

    @Test
    void concurrentCancelKeeps202WhenFirstSucceedsBeforeSecondView() throws Exception {
        assertSecondRequestKeepsLockTimeState(false);
    }

    // ---------- 같은 멱등 키의 동시 충돌 (L-1) ----------

    /** 두 요청이 모두 소유자를 읽은 뒤(= 멱등 행 조회 전)에 함께 진행하도록 맞춘다. 둘 다 "행 없음"을 보게 된다. */
    private void syncBothBeforeIdempotencyLookup() {
        CountDownLatch arrived = new CountDownLatch(2);
        doAnswer(invocation -> {
            arrived.countDown();
            if (!arrived.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("동기화 대기 시간 초과");
            }
            return null;
        }).when(hooks).afterOwnerRead(anyLong());
    }

    @Test
    void sameKeyConcurrentCancelCollidesOnceAndReplays() throws Exception {
        long paymentId = paidPayment("O-6050");
        syncBothBeforeIdempotencyLookup();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<CancelOutcome> first = executor.submit(() -> cancel("c-same", paymentId));
            Future<CancelOutcome> second = executor.submit(() -> cancel("c-same", paymentId));

            List<CancelResultKind> kinds = List.of(first.get(WAIT_SECONDS, TimeUnit.SECONDS).kind(),
                    second.get(WAIT_SECONDS, TimeUnit.SECONDS).kind());

            // 호출한 쪽은 CANCELED, 충돌로 재조회한 쪽은 그 시점의 현재 상태(CANCELED 또는 IN_PROGRESS)
            assertThat(kinds).contains(CancelResultKind.CANCELED)
                    .allMatch(k -> k == CancelResultKind.CANCELED || k == CancelResultKind.IN_PROGRESS);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelIdempotencyRows()).isEqualTo(1);
        assertThat(cancelAttempts(paymentId)).hasSize(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        // 유일 제약 충돌 -> 롤백 -> 재조회 경로를 실제로 탔다
        verify(cancelPreparation, times(1)).findExisting(any());
    }

    @Test
    void sameKeyDifferentPaymentsConcurrentCancelAllowsOnlyOne() throws Exception {
        long p1 = paidPayment("O-6051");
        long p2 = paidPayment("O-6052");
        syncBothBeforeIdempotencyLookup();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Map<Long, Future<CancelOutcome>> futures = new java.util.LinkedHashMap<>();
        try {
            futures.put(p1, executor.submit(() -> cancel("c-same", p1)));
            futures.put(p2, executor.submit(() -> cancel("c-same", p2)));

            long winner = -1;
            long loser = -1;
            for (Map.Entry<Long, Future<CancelOutcome>> entry : futures.entrySet()) {
                try {
                    assertThat(entry.getValue().get(WAIT_SECONDS, TimeUnit.SECONDS).kind())
                            .isEqualTo(CancelResultKind.CANCELED);
                    winner = entry.getKey();
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOfSatisfying(PaymentException.class,
                            pe -> assertThat(pe.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));
                    loser = entry.getKey();
                }
            }

            assertThat(winner).isPositive();
            assertThat(loser).isPositive();
            assertThat(paymentStatus(winner)).isEqualTo("CANCELED");
            // 충돌한 결제는 아무 흔적 없이 PAID·APPROVED로 남는다
            assertThat(paymentStatus(loser)).isEqualTo("PAID");
            assertThat(legStatus(loser)).isEqualTo("APPROVED");
            assertThat(cancelAttempts(loser)).isEmpty();
            assertThat(count("""
                    SELECT COUNT(*) FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id
                    JOIN payment_leg l ON l.id = a.leg_id
                    WHERE l.payment_id = ? AND t.task_type = 'INQUIRE_CANCELLATION'""", loser)).isZero();
            assertThat(cancelEntries(loser)).isZero();
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(cancelIdempotencyRows()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        verify(cancelPreparation, times(1)).findExisting(any());
    }

    // ---------- 금액 불일치의 예약 시각과 커밋 후 로그 (L-2) ----------

    private static final long MISMATCH_AMOUNT = 61_235;

    private List<String> cancelMismatchWarnLines(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("취소 금액 불일치")).toList();
    }

    @Test
    void amountMismatchSchedulesFirstCheckAndWarnsOncePerAttempt(CapturedOutput output) {
        long canceledMismatch = paidPayment("O-6060");
        long rejectedMismatch = paidPayment("O-6061");
        PreparedCancel first = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "c-1", canceledMismatch));
        PreparedCancel second = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "c-2", rejectedMismatch));

        cancelCompletion.applyResult(first.cancelAttemptId(),
                new CancelResult.Canceled("cx-ext-9917", Money.won(MISMATCH_AMOUNT)));
        cancelCompletion.applyResult(second.cancelAttemptId(),
                new CancelResult.Rejected("rj-code-4471", Money.won(MISMATCH_AMOUNT)));

        Instant expected = testTime.now().plusSeconds(5);
        for (long paymentId : new long[] {canceledMismatch, rejectedMismatch}) {
            long attemptId = cancelAttemptId(paymentId);
            Map<String, Object> attempt = jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?",
                    attemptId);
            assertThat(toInstant(attempt.get("next_check_at"))).isEqualTo(expected);
            assertThat(toInstant(taskRow(attemptId).get("next_run_at"))).isEqualTo(expected);
        }
        List<String> warns = cancelMismatchWarnLines(output);
        assertThat(warns).hasSize(2).allSatisfy(line -> assertThat(line).contains(" WARN ")
                .doesNotContain(String.valueOf(AMOUNT)).doesNotContain(String.valueOf(MISMATCH_AMOUNT))
                .doesNotContain("cx-ext-9917").doesNotContain("rj-code-4471"));
    }

    @Test
    void amountMismatchWarnIsNotLoggedWhenTransactionRollsBack(CapturedOutput output) {
        long paymentId = paidPayment("O-6062");
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        // 경고 콜백이 등록된 뒤(작업 갱신 단계)에 실패하도록 주입한다
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doThrow(
                new IllegalStateException("작업 갱신 실패 주입")).when(recoveryScheduling)
                .scheduleInquiryAfterUnknown(anyLong(), eq(RecoveryScheduling.INQUIRE_CANCELLATION), any(), any()));

        assertThatThrownBy(() -> cancelCompletion.applyResult(prepared.cancelAttemptId(),
                new CancelResult.Canceled("cx-ext-9917", Money.won(MISMATCH_AMOUNT))))
                .isInstanceOf(IllegalStateException.class);

        assertThat(cancelMismatchWarnLines(output)).isEmpty();
        // 롤백돼 TX1 직후 상태 그대로다
        assertThat(attemptStatus(prepared.cancelAttemptId())).isEqualTo("SENDING");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
    }

    // ---------- 승인 결제사·원거래 ID 전달 (L-3) ----------

    @Test
    void retryAfterRejectKeepsOriginalAuthorizationReference() {
        long paymentId = paidPayment("O-6070");
        String extTxId = authorizationExtTxId(paymentId);
        mockGateway.armCancellationFault(extTxId, "REJECT", 0);
        cancel("c-1", paymentId);

        cancel("c-2", paymentId);

        ArgumentCaptor<CancellationRequest> captor = ArgumentCaptor.forClass(CancellationRequest.class);
        verify(gateway, times(2)).cancel(captor.capture());
        assertThat(captor.getAllValues()).hasSize(2).allSatisfy(request -> {
            assertThat(request.provider()).isEqualTo("A");
            assertThat(request.originalExtTxId()).isEqualTo(extTxId);
            assertThat(request.amount()).isEqualTo(Money.won(AMOUNT));
        });
        assertThat(captor.getAllValues().get(0).merchantRequestId())
                .isNotEqualTo(captor.getAllValues().get(1).merchantRequestId());
    }

    @Test
    void cancelAfterOthersRejectionStartsNewAttempt() {
        long paymentId = paidPayment("O-6024");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        assertThat(cancel("c-A", paymentId).kind()).isEqualTo(CancelResultKind.REJECTED);

        CancelOutcome b = cancel("c-B", paymentId);

        assertThat(b.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelAttempts(paymentId)).hasSize(2);
    }

    // ---------- 취소 건 ----------

    private static final long ORDER_MEMBER = 1L;
    private static final long TOTAL = 100_000;
    private static final long POINT = 20_000;

    /** 카드 80,000 + 포인트 20,000 결제. 품목이 있으면 확정본이 생긴다. */
    private long paidComposite(String orderRef, boolean withItems) {
        testPoints.earn(ORDER_MEMBER, POINT, testTime.now().plus(Duration.ofDays(30)));
        if (withItems) {
            testOrders.createWithItems(orderRef, Channel.ONLINE, 0,
                    new QuoteItem("A", Money.won(60_000), Money.ZERO),
                    new QuoteItem("B", Money.won(40_000), Money.ZERO));
        } else {
            testOrders.create(orderRef, Channel.ONLINE, TOTAL);
        }
        return paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT)),
                        new LegSpec(PaymentMethod.POINT, Money.won(POINT))), "mock-approve")).view().paymentId();
    }

    private List<Map<String, Object>> cancelRecords(long paymentId) {
        return jdbcTemplate.queryForList("SELECT * FROM payment_cancel WHERE payment_id = ? ORDER BY id",
                paymentId);
    }

    private Long linkedCancelId(String key) {
        return jdbcTemplate.queryForObject("SELECT payment_cancel_id FROM idempotency_request"
                + " WHERE operation = 'CANCEL_PAYMENT' AND idem_key = ?", Long.class, key);
    }

    @Test
    void fullCancelCreatesOneCancelRecord() {
        for (boolean withItems : new boolean[] {false, true}) {
            String suffix = withItems ? "items" : "plain";
            long paymentId = paidComposite("O-7000-" + suffix, withItems);

            assertThat(cancel("c-" + suffix, paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
            assertThat(cancel("again-" + suffix, paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

            assertThat(cancelRecords(paymentId)).singleElement().satisfies(row -> assertThat(row)
                    .containsEntry("status", "COMPLETED")
                    .containsEntry("card_amount", AMOUNT)
                    .containsEntry("point_amount", POINT)
                    .containsEntry("attempt_id", cancelAttemptId(paymentId)));
            long cancelId = ((Number) cancelRecords(paymentId).getFirst().get("id")).longValue();
            assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL' AND cancel_id = ?",
                    cancelId)).isEqualTo(2);
            // 완료 뒤에 새 키로 관찰한 요청도 같은 취소 건에 연결된다
            assertThat(linkedCancelId("c-" + suffix)).isEqualTo(cancelId);
            assertThat(linkedCancelId("again-" + suffix)).isEqualTo(cancelId);
            assertThat(count("SELECT COUNT(*) FROM payment_cancel_item WHERE cancel_id = ?", cancelId))
                    .isEqualTo(withItems ? 2 : 0);
            assertThat(count("SELECT COUNT(*) FROM payment_cancel_item WHERE cancel_id = ?"
                    + " AND completed_line_id = quote_line_id", cancelId)).isEqualTo(withItems ? 2 : 0);
            assertThat(jdbcTemplate.queryForList("SELECT canceled_amount = amount FROM payment_leg"
                    + " WHERE payment_id = ?", Long.class, paymentId)).containsExactly(1L, 1L);
        }
    }

    /** C-17: 닫힌 키의 재생은 뒤에 다른 키의 취소가 어떻게 되든 거절이다. */
    private void assertClosedKeyStaysRejected(long paymentId, String closedKey, String nextKey) {
        String extTxId = authorizationExtTxId(paymentId);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        mockGateway.armCancellationFault(extTxId, "DELAY_AFTER_SAVE", OVER_READ_TIMEOUT_MILLIS);
        assertThat(cancel(nextKey, paymentId).kind()).isEqualTo(CancelResultKind.IN_PROGRESS);

        assertThat(cancel(closedKey, paymentId).kind()).isEqualTo(CancelResultKind.REJECTED);

        testTime.advance(Duration.ofSeconds(10));
        recoveryWorker.runOnce("worker-closed-key");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancel(closedKey, paymentId).kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(cancel(nextKey, paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelAttempts(paymentId)).hasSize(2);
    }

    @Test
    void closedKeyStaysRejected() {
        long rejected = paidPayment("O-7001");
        mockGateway.armCancellationFault(authorizationExtTxId(rejected), "REJECT", 0);
        assertThat(cancel("closed-1", rejected).kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(cancelRecords(rejected)).extracting(row -> row.get("status")).containsExactly("REJECTED");
        assertClosedKeyStaysRejected(rejected, "closed-1", "next-1");

        long dropped = paidPayment("O-7002");
        mockGateway.armCancellationFault(authorizationExtTxId(dropped), "DROP_BEFORE_SAVE", 0);
        assertThat(cancel("closed-2", dropped).kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        testTime.advance(Duration.ofMinutes(6));
        recoveryWorker.runOnce("worker-closed-key");
        assertThat(cancelRecords(dropped)).extracting(row -> row.get("status")).containsExactly("NOT_PROCESSED");
        assertClosedKeyStaysRejected(dropped, "closed-2", "next-2");
    }

    /** C-9a의 앞부분. */
    @Test
    void firstRequestReportsOwnCancelWhenRecoveryWins() {
        long paymentId = paidPayment("O-7003");
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            testTime.advance(Duration.ofSeconds(11));
            assertThat(recoveryWorker.runOnce("worker-wins")).isEqualTo(1);
            return result;
        }).when(gateway).cancel(any(CancellationRequest.class));

        CancelOutcome outcome = cancel("c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(outcome.view().status().name()).isEqualTo("CANCELED");
        // 자기 결과를 반영하지 못했으므로 취소 건의 상태로 답한다
        verify(query).cancelOutcome(eq(paymentId), eq(linkedCancelId("c-1")));
        assertThat(cancelRecords(paymentId)).extracting(row -> row.get("status")).containsExactly("COMPLETED");
        assertThat(cancelEntries(paymentId)).isEqualTo(1);
    }

    @Test
    void legacyIdempotencyRowFollowsPaymentStatus() {
        long paymentId = paidPayment("O-7004");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        cancel("legacy", paymentId);
        // 취소 건이 없던 때의 행
        assertThat(jdbcTemplate.update("UPDATE idempotency_request SET payment_cancel_id = NULL"
                + " WHERE idem_key = 'legacy'")).isEqualTo(1);
        assertThat(cancel("legacy", paymentId).kind()).isEqualTo(CancelResultKind.REJECTED);

        cancel("c-2", paymentId);

        assertThat(cancel("legacy", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);
    }

    @Test
    void brokenZeroShareLegRollsBackEverything() {
        long paymentId = paidComposite("O-7005", false);
        PreparedCancel prepared = cancelPreparation.prepare(
                new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        long cancelId = ((Number) cancelRecords(paymentId).getFirst().get("id")).longValue();
        // 카드만 취소하는 취소 건으로 바꾸고, 확정 직전에 POINT Leg에 이번 취소 건의 원장을 끼워 넣는다
        jdbcTemplate.update("UPDATE payment_cancel SET point_amount = 0 WHERE id = ?", cancelId);
        assertThat(jdbcTemplate.update("INSERT INTO payment_entry (leg_id, action, amount, source_ref, cancel_id,"
                + " created_at) SELECT id, 'CANCEL', amount, CONCAT('POINT:RESTORE:', id, ':', ?), ?, NOW(6)"
                + " FROM payment_leg WHERE payment_id = ? AND method = 'POINT'", cancelId, cancelId, paymentId))
                .isEqualTo(1);
        List<List<Map<String, Object>>> before = snapshot();
        List<Map<String, Object>> cancelsBefore = cancelRecords(paymentId);

        assertThatThrownBy(() -> cancelCompletion.applyResult(prepared.cancelAttemptId(),
                new CancelResult.Canceled("cx-broken", Money.won(AMOUNT))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("취소 근거 불일치(I-03): 몫이 0인 Leg에 이번 취소 원장이 있습니다");

        assertThat(snapshot()).isEqualTo(before);
        assertThat(cancelRecords(paymentId)).isEqualTo(cancelsBefore);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(attemptStatus(prepared.cancelAttemptId())).isEqualTo("SENDING");
        assertThat(count("SELECT SUM(canceled_amount) FROM payment_leg WHERE payment_id = ?", paymentId)).isZero();
    }

    private long cancelId(long paymentId) {
        return ((Number) cancelRecords(paymentId).getFirst().get("id")).longValue();
    }

    private interface CancelApply {
        void apply(Payment payment, PaymentLeg cardLeg, PaymentAttempt attempt);
    }

    /**
     * 복구·TX2와 같은 순서로 잠근 뒤 부른다. 거부는 아무것도 바꾸기 전이어야 하므로 롤백 전의 객체 상태도 본다.
     */
    private void assertRejectedBeforeAnyChange(long attemptId, CancelApply action, String message) {
        List<List<Map<String, Object>>> before = snapshot();
        List<Map<String, Object>> cancelsBefore = jdbcTemplate.queryForList("SELECT * FROM payment_cancel ORDER BY id");

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            long legId = attempts.findLegIdById(attemptId).orElseThrow();
            Payment payment = payments.findForUpdateById(legs.findPaymentIdById(legId).orElseThrow()).orElseThrow();
            PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
            PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();
            assertThatThrownBy(() -> action.apply(payment, leg, attempt))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith(message);
            assertThat(payment.status()).isEqualTo(PaymentStatus.CANCELING);
            assertThat(leg.status()).isEqualTo(LegStatus.CANCELING);
            assertThat(attempt.status()).isEqualTo(AttemptStatus.SENDING);
        })).isInstanceOf(UnexpectedRollbackException.class);

        assertThat(snapshot()).isEqualTo(before);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM payment_cancel ORDER BY id")).isEqualTo(cancelsBefore);
    }

    private void assertEveryCancelResultRejected(long attemptId, String message) {
        assertRejectedBeforeAnyChange(attemptId,
                (payment, leg, attempt) -> applier.cancel(payment, leg, attempt, "cx-1", testTime.now()), message);
        assertRejectedBeforeAnyChange(attemptId,
                (payment, leg, attempt) -> applier.cancelRejected(payment, leg, attempt, testTime.now()), message);
        assertRejectedBeforeAnyChange(attemptId,
                (payment, leg, attempt) -> applier.cancelNotProcessed(payment, leg, attempt, testTime.now()), message);
    }

    @Test
    void attemptWithoutCancelRecordIsRejected() {
        long paymentId = paidPayment("O-7010");
        long attemptId = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId))
                .cancelAttemptId();
        jdbcTemplate.update("UPDATE payment_cancel SET attempt_id = NULL WHERE attempt_id = ?", attemptId);

        assertEveryCancelResultRejected(attemptId, "취소 건이 없습니다");
    }

    @Test
    void cancelRecordOfAnotherPaymentIsRejected() {
        long first = paidPayment("O-7011");
        long second = paidPayment("O-7012");
        long attemptId = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-1", first))
                .cancelAttemptId();
        cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "c-2", second));
        // 첫 결제의 시도를 둘째 결제의 취소 건이 가리키게 한다
        jdbcTemplate.update("UPDATE payment_cancel SET attempt_id = NULL WHERE attempt_id = ?", attemptId);
        jdbcTemplate.update("UPDATE payment_cancel SET attempt_id = ? WHERE payment_id = ?", attemptId, second);

        assertEveryCancelResultRejected(attemptId, "취소 건이 결제에 속하지 않습니다");

        // 확정 공통부도 스스로 거부한다
        assertRejectedBeforeAnyChange(attemptId, (payment, leg, attempt) -> finalizer.complete(payment,
                cancels.findByAttemptId(attemptId).orElseThrow(), leg, null, testTime.now()),
                "취소 건이 결제에 속하지 않습니다");
    }

    @Test
    void ledgerMismatchAfterPointRestoreRollsBackPoints() {
        long paymentId = paidComposite("O-7013", false);
        PreparedCancel prepared = cancelPreparation.prepare(
                new CancelCommand(TestCallers.MEMBER, "c-1", paymentId));
        // 확정 전에 CARD Leg에 다른 취소 원장을 끼워 넣어 누적액과 원장 합이 어긋나게 한다.
        // 검사는 포인트를 복원한 뒤에 돈다
        assertThat(jdbcTemplate.update("INSERT INTO payment_entry (leg_id, action, amount, source_ref, created_at)"
                + " SELECT id, 'CANCEL', 1, CONCAT('CANCEL:X:', id), NOW(6) FROM payment_leg"
                + " WHERE payment_id = ? AND method = 'CARD'", paymentId)).isEqualTo(1);
        List<List<Map<String, Object>>> before = snapshot();
        List<Map<String, Object>> cancelsBefore = cancelRecords(paymentId);
        PointInvariants.Snapshot pointsBefore = PointInvariants.snapshot(jdbcTemplate, ORDER_MEMBER);

        assertThatThrownBy(() -> cancelCompletion.applyResult(prepared.cancelAttemptId(),
                new CancelResult.Canceled("cx-broken", Money.won(AMOUNT))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("취소 근거 불일치(I-03)");

        assertThat(PointInvariants.snapshot(jdbcTemplate, ORDER_MEMBER)).isEqualTo(pointsBefore);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(cancelRecords(paymentId)).isEqualTo(cancelsBefore);
    }

    /**
     * 확정본이 없는 결제는 품목을 골라 취소할 수 없으므로, TX1이 만든 취소 건의 몫을 SQL로 줄여 품목 없이 확정
     * 경로를 확인한다. 남은 취소는 TX1이 남은 금액으로 계산한다. 카드 몫이 남지 않으면 결제사를 부르지 않고 TX1에서 끝난다.
     */
    @Test
    void partialSharesAreConfirmedAndTheRestIsCanceledLater() {
        for (long firstCard : new long[] {30_000, AMOUNT}) {
            String suffix = Long.toString(firstCard);
            long paymentId = paidComposite("O-7007-" + suffix, false);
            PreparedCancel first = cancelPreparation.prepare(
                    new CancelCommand(TestCallers.MEMBER, "first-" + suffix, paymentId));
            jdbcTemplate.update("UPDATE payment_cancel SET card_amount = ?, point_amount = 5000"
                    + " WHERE attempt_id = ?", firstCard, first.cancelAttemptId());
            jdbcTemplate.update("UPDATE payment_attempt SET amount = ? WHERE id = ?", firstCard,
                    first.cancelAttemptId());

            assertThat(cancelCompletion.applyResult(first.cancelAttemptId(),
                    new CancelResult.Canceled("cx-part-" + suffix, Money.won(firstCard))))
                    .contains(CancelResultKind.CANCELED);

            assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
            assertThat(legAmounts(paymentId)).containsExactly(
                    firstCard == AMOUNT ? "CARD:CANCELED:80000" : "CARD:APPROVED:30000", "POINT:APPROVED:5000");

            assertThat(cancel("rest-" + suffix, paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
            assertThat(legAmounts(paymentId)).containsExactly("CARD:CANCELED:80000", "POINT:CANCELED:20000");
            assertThat(cancelRecords(paymentId)).extracting(row -> row.get("card_amount"), row -> row.get("status"))
                    .containsExactly(tuple(firstCard, "COMPLETED"), tuple(AMOUNT - firstCard, "COMPLETED"));
            assertThat(cancelAttempts(paymentId)).hasSize(firstCard == AMOUNT ? 1 : 2);
        }
    }

    private List<String> legAmounts(long paymentId) {
        return jdbcTemplate.queryForList("SELECT CONCAT(method, ':', status, ':', canceled_amount) FROM payment_leg"
                + " WHERE payment_id = ? ORDER BY method", String.class, paymentId);
    }

    @Test
    void compensationHasNoCancelRecord() {
        testPoints.earn(ORDER_MEMBER, 30_000, testTime.now().plus(Duration.ofDays(30)));

        long paymentId = compensatedPayment("O-7006");

        assertThat(count("SELECT COUNT(*) FROM payment_cancel")).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL' AND cancel_id IS NULL"))
                .isEqualTo(1);
        assertThat(count("SELECT canceled_amount FROM payment_leg WHERE payment_id = ? AND method = 'CARD'",
                paymentId)).isEqualTo(AMOUNT);
    }

    // ---------- 주문·결제 요청과의 상호작용 ----------

    @Test
    void canceledOrderRejectsNewPayment() {
        long paymentId = paidPayment("O-6025");
        cancel("c-1", paymentId);

        assertThatThrownBy(() -> paymentService.pay(command("PAY-again", "O-6025", AMOUNT, "mock-approve")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT));
    }

    @Test
    void sameKeyForPayAndCancelDoesNotCollide() {
        testOrders.create("O-6026", Channel.ONLINE, AMOUNT);
        long paymentId = paymentService.pay(command("k-1", "O-6026", AMOUNT, "mock-approve")).view().paymentId();

        CancelOutcome outcome = cancel("k-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(count("SELECT COUNT(*) FROM idempotency_request WHERE idem_key = 'k-1'")).isEqualTo(2);
    }

    @Test
    void payReplayOfCanceledPaymentIs200() {
        testOrders.create("O-6027", Channel.ONLINE, AMOUNT);
        PayOutcome created = paymentService.pay(command("k-pay", "O-6027", AMOUNT, "mock-approve"));
        cancel("c-1", created.view().paymentId());

        PayOutcome replay = paymentService.pay(command("k-pay", "O-6027", AMOUNT, "mock-approve"));

        assertThat(replay.created()).isFalse();
        assertThat(replay.view().status().name()).isEqualTo("CANCELED");
        assertThat(replay.view().status().isFinal()).isTrue();
    }
}
