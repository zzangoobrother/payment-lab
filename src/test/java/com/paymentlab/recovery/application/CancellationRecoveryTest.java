package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PreparedCancel;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 취소 조회 처리기(CANCELING 복구)와 취소 충돌 경고. 취소를 TX1까지만 진행하고(PreparedCancel) 결제사 호출을 직접
 * 조절해 UNKNOWN을 만든 뒤 작업자를 직접 실행한다.
 */
@ExtendWith(OutputCaptureExtension.class)
class CancellationRecoveryTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";
    private static final long WAIT_SECONDS = 20;
    private static final String FMT = "'%Y-%m-%dT%H:%i:%sZ'";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    CancelPreparation cancelPreparation;
    @Autowired
    CancelService cancelService;
    @Autowired
    CancellationInquiryHandler handler;
    @Autowired
    PlatformTransactionManager transactionManager;

    /** 취소 TX1만 끝낸 상태(결제사 호출 전 중단). */
    private record PreparedCancelState(long paymentId, PreparedCancel prepared) {
        long attemptId() {
            return prepared.cancelAttemptId();
        }
    }

    private PreparedCancelState prepareCancel(String orderRef) {
        long paymentId = paidPayment(orderRef);
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                "C-" + orderRef, paymentId));
        return new PreparedCancelState(paymentId, prepared);
    }

    /** TX1 뒤 결제사가 취소를 처리했지만 앱은 응답을 반영하지 못한 상태를 만든다(CANCELED 행이 Mock에 남는다). */
    private PreparedCancelState prepareCanceledAtGateway(String orderRef) {
        PreparedCancelState state = prepareCancel(orderRef);
        gateway.cancel(state.prepared().request());
        return state;
    }

    private long cancelEntries() {
        return count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'");
    }

    private String nextRunAt(long attemptId) {
        return jdbcTemplate.queryForObject(
                "SELECT DATE_FORMAT(next_run_at, " + FMT + ") FROM recovery_task WHERE attempt_id = ?",
                String.class, attemptId);
    }

    /** Mock DB의 취소 기록 한 행을 직접 고친다. */
    private void updateMockCancellation(String sql, Object... args) throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private String merchantRequestId(long attemptId) {
        return jdbcTemplate.queryForObject("SELECT merchant_request_id FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    @Test
    void inquiryCanceledConfirmsCancel() {
        PreparedCancelState s = prepareCanceledAtGateway("O-7001");
        testTime.advance(Duration.ofSeconds(10));

        int processed = worker.runOnce(OWNER);

        assertThat(processed).isEqualTo(1);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELED");
        assertThat(legStatus(s.paymentId())).isEqualTo("CANCELED");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SUCCEEDED");
        assertThat(cancelEntries()).isEqualTo(1);
        Map<String, Object> entry = jdbcTemplate.queryForMap(
                "SELECT * FROM payment_entry WHERE action = 'CANCEL' AND attempt_id = ?", s.attemptId());
        assertThat(((Number) entry.get("amount")).longValue()).isEqualTo(AMOUNT);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(1);
    }

    @Test
    void inquiryRejectedRestoresPaid() throws Exception {
        PreparedCancelState s = prepareCanceledAtGateway("O-7002");
        // 결제사 기록을 같은 금액의 거절로 바꿔 놓는다(생성 컬럼 canceled_original_ext_tx_id는 자동으로 비워진다)
        updateMockCancellation("UPDATE mock_cancellation SET status = 'REJECTED', reject_code = 'TEST_REJECT', "
                + "cancel_ext_tx_id = NULL WHERE cancel_request_id = ?", merchantRequestId(s.attemptId()));
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(legStatus(s.paymentId())).isEqualTo("APPROVED");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("REJECTED");
        assertThat(cancelEntries()).isZero();
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
    }

    /** 앱 read timeout(2초)을 넘기는 지연. */
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

    /** 실제 취소 API가 TX2 timeout으로 UNKNOWN이 된 상태. 결제사는 지연 뒤 CANCELED를 저장한다. */
    private long unknownCancelAttempt(long paymentId, String key) {
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);
        CancelOutcome outcome = cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId));
        assertThat(outcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        long attemptId = jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL'""", Long.class, paymentId);
        // 출발 상태 증명: 앱 Attempt는 SENDING이 아니라 UNKNOWN이다
        assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        return attemptId;
    }

    @Test
    void unknownCancelIsConfirmedByInquiry() {
        long paymentId = paidPayment("O-7012");
        long attemptId = unknownCancelAttempt(paymentId, "C-unknown-ok");
        assertThat(cancelEntries()).isZero();
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(attemptStatus(attemptId)).isEqualTo("SUCCEEDED");
        assertThat(cancelEntries()).isEqualTo(1);
        assertThat(taskRow(attemptId).get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(1);
    }

    @Test
    void unknownCancelRejectedByGatewayRestoresPaid() throws Exception {
        long paymentId = paidPayment("O-7013");
        long attemptId = unknownCancelAttempt(paymentId, "C-unknown-rej");
        updateMockCancellation("UPDATE mock_cancellation SET status = 'REJECTED', reject_code = 'TEST_REJECT', "
                + "cancel_ext_tx_id = NULL WHERE cancel_request_id = ?", merchantRequestId(attemptId));
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId)).isEqualTo("APPROVED");
        assertThat(attemptStatus(attemptId)).isEqualTo("REJECTED");
        assertThat(cancelEntries()).isZero();
        assertThat(taskRow(attemptId).get("state")).isEqualTo("DONE");
    }

    @Test
    void inquiryNotFoundFinalRestoresPaidAsNotSent() {
        PreparedCancelState s = prepareCancel("O-7003");
        // 결제사 호출 없이 유효 기한(5분)이 지난다
        testTime.advance(Duration.ofMinutes(6));

        worker.runOnce(OWNER);

        assertThat(attemptStatus(s.attemptId())).isEqualTo("NOT_SENT");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(legStatus(s.paymentId())).isEqualTo("APPROVED");
        assertThat(cancelEntries()).isZero();
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        // 확정 미처리이므로 새 취소가 가능하다
        CancelOutcome retry = cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-retry", s.paymentId()));
        assertThat(retry.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELED");
    }

    @Test
    void inquiryBeforeWindowKeepsCanceling() {
        PreparedCancelState s = prepareCancel("O-7004");
        testTime.advance(Duration.ofSeconds(10));
        Instant now = testTime.now();

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(task.get("last_outcome")).isEqualTo("NOT_FOUND");
        assertThat(nextRunAt(s.attemptId())).isEqualTo(now.plusSeconds(15).toString());
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(legStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(cancelEntries()).isZero();
    }

    @Test
    void inquiryConflictKeepsCancelingAndWarnsOnce(CapturedOutput output) {
        PreparedCancelState s = prepareCancel("O-7005");
        // 같은 원거래에 다른 취소 요청이 이미 성공했다
        assertThat(mockGateway.cancelStatus("OTHER-CANCEL-7005", authorizationExtTxId(s.paymentId()), AMOUNT,
                testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofMinutes(6));

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(countOccurrences(output.getAll(), "취소 조회 충돌")).isEqualTo(1);

        // 같은 충돌이 반복돼도 WARN은 늘지 않고 격리하지도 않는다
        testTime.advance(Duration.ofMinutes(2));
        worker.runOnce(OWNER);

        task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("retry_count")).isEqualTo(2);
        assertThat(task.get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(countOccurrences(output.getAll(), "취소 조회 충돌")).isEqualTo(1);
        assertThat(cancelEntries()).isZero();
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(2);
    }

    @Test
    void inquiryAmountMismatchKeepsCanceling(CapturedOutput output) throws Exception {
        PreparedCancelState s = prepareCanceledAtGateway("O-7006");
        updateMockCancellation("UPDATE mock_cancellation SET amount = ? WHERE cancel_request_id = ?", 79_123L,
                merchantRequestId(s.attemptId()));
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("AMOUNT_MISMATCH");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(cancelEntries()).isZero();
        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain("79123", "79,123");

        // 같은 결과가 반복돼도 WARN은 늘지 않는다
        testTime.advance(Duration.ofMinutes(2));
        worker.runOnce(OWNER);

        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(2);
        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(1);
    }

    @Test
    void inquiryRejectedAmountMismatchKeepsCanceling() throws Exception {
        long paymentId = paidPayment("O-7014");
        long attemptId = unknownCancelAttempt(paymentId, "C-rej-mismatch");
        // 거절 기록이지만 요청과 다른 양의 금액이다
        updateMockCancellation("UPDATE mock_cancellation SET status = 'REJECTED', reject_code = 'TEST_REJECT', "
                + "cancel_ext_tx_id = NULL, amount = ? WHERE cancel_request_id = ?", 79_123L,
                merchantRequestId(attemptId));
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(attemptId);
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("AMOUNT_MISMATCH");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");
        assertThat(cancelEntries()).isZero();
    }

    @Test
    void inquiryPendingAndFailedKeepCanceling() {
        PreparedCancelState pending = prepareCancel("O-7007");
        // HOLD로 멈춘 취소는 결제사 기록이 PENDING이다. 앱은 read timeout으로 응답을 받지 못한다
        mockGateway.armCancellationFault(authorizationExtTxId(pending.paymentId()), "HOLD", 0);
        String requestId = merchantRequestId(pending.attemptId());
        try {
            gateway.cancel(pending.prepared().request());
            testTime.advance(Duration.ofSeconds(10));

            worker.runOnce(OWNER);

            assertThat(taskRow(pending.attemptId()).get("last_outcome")).isEqualTo("PENDING");
            assertThat(taskRow(pending.attemptId()).get("retry_count")).isEqualTo(1);
            assertThat(paymentStatus(pending.paymentId())).isEqualTo("CANCELING");
            assertThat(attemptStatus(pending.attemptId())).isEqualTo("UNKNOWN");
        } finally {
            mockGateway.releaseCancellation(requestId);
        }

        PreparedCancelState failed = prepareCancel("O-7008");
        testTime.advance(Duration.ofSeconds(10));
        // 어댑터는 통신 실패를 Failed로 바꿔 돌려주므로 같은 결과를 직접 지정한다
        doReturn(new CancellationInquiryResult.Failed("timeout")).when(gateway).inquireCancellation(any());

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(failed.attemptId());
        assertThat(task.get("last_outcome")).isEqualTo("INQUIRY_FAILED");
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(paymentStatus(failed.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(failed.attemptId())).isEqualTo("UNKNOWN");
    }

    @Test
    void inquiryUsesOriginalExtTxIdAndRequestedAt() {
        PreparedCancelState s = prepareCanceledAtGateway("O-7009");
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        ArgumentCaptor<CancellationInquiryRequest> captor = ArgumentCaptor.forClass(CancellationInquiryRequest.class);
        verify(gateway).inquireCancellation(captor.capture());
        CancellationInquiryRequest request = captor.getValue();
        assertThat(request.originalExtTxId()).isEqualTo(authorizationExtTxId(s.paymentId()));
        assertThat(request.merchantRequestId()).isEqualTo(merchantRequestId(s.attemptId()));
        java.time.LocalDateTime createdAt = (java.time.LocalDateTime) jdbcTemplate
                .queryForMap("SELECT created_at FROM payment_attempt WHERE id = ?", s.attemptId()).get("created_at");
        assertThat(request.requestedAt()).isEqualTo(createdAt.toInstant(ZoneOffset.UTC));
    }

    @Test
    void staleCancelResultIsDiscarded() {
        PreparedCancelState s = prepareCanceledAtGateway("O-7010");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        // A의 lease(30s)가 만료된다
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask b = claimer.claimNext("worker-b").orElseThrow();
        handler.apply(b, handler.inquire(b));
        Map<String, Object> before = taskRow(s.attemptId());

        handler.apply(a, new CancellationInquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(before.get("state")).isEqualTo("DONE");
        assertThat(before.get("retry_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELED");
        assertThat(cancelEntries()).isEqualTo(1);
    }

    @Test
    void staleCancelResultIsDiscardedWhileNewOwnerIsPending(CapturedOutput output) {
        PreparedCancelState s = prepareCanceledAtGateway("O-7015");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        CancellationInquiryResult resultOfA = handler.inquire(a);
        assertThat(resultOfA).isInstanceOf(CancellationInquiryResult.Canceled.class);
        // A의 lease(30s)가 만료되고 B가 재선점한다. B는 아직 반영하지 않았다
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask b = claimer.claimNext("worker-b").orElseThrow();
        assertThat(b.version()).isNotEqualTo(a.version());
        Map<String, Object> before = taskRow(s.attemptId());
        assertThat(before.get("state")).isEqualTo("PENDING");
        assertThat(before.get("lease_owner")).isEqualTo("worker-b");

        handler.apply(a, resultOfA);

        assertThat(output.getAll()).contains("reason=VERSION_CHANGED");
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(legStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(cancelEntries()).isZero();

        // version은 같고 owner만 다른 선점 값은 OWNER_CHANGED로 막힌다
        ClaimedTask otherOwner = new ClaimedTask(b.taskId(), b.attemptId(), b.taskType(), b.operation(),
                b.version(), "worker-x", b.provider(), b.merchantRequestId(), b.requestedAt(),
                b.originalExtTxId(), b.alert());

        handler.apply(otherOwner, resultOfA);

        assertThat(output.getAll()).contains("reason=OWNER_CHANGED");
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(cancelEntries()).isZero();

        // 유효한 B의 결과는 정상 반영된다
        handler.apply(b, handler.inquire(b));

        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELED");
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(cancelEntries()).isEqualTo(1);
    }

    @Test
    void originalExtTxIdMismatchDiscardsCancellationResult(CapturedOutput output) {
        PreparedCancelState s = prepareCanceledAtGateway("O-7016");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        CancellationInquiryResult result = handler.inquire(claimed);
        assertThat(result).isInstanceOf(CancellationInquiryResult.Canceled.class);
        String originalId = authorizationExtTxId(s.paymentId());
        String changedId = "CHANGED-EXT-SENTINEL-7016";
        // 선점 뒤 원장이 가리키는 승인 Attempt의 거래 ID만 바뀐다(취소 Attempt와 작업은 그대로)
        long authorizationAttemptId = jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", Long.class, s.paymentId());
        assertThat(jdbcTemplate.update("UPDATE payment_attempt SET ext_tx_id = ? WHERE id = ?", changedId,
                authorizationAttemptId)).isEqualTo(1);
        Map<String, Object> before = taskRow(s.attemptId());
        int logOffset = output.getAll().length();

        Optional<ApplyFailure> failure = handler.apply(claimed, result);

        // 반영 단계는 REQUEST_MISMATCH를 실패 사유로 돌려주고, 작업자가 반영 트랜잭션 뒤에 기록기로 기록한다
        assertThat(failure).contains(ApplyFailure.REQUEST_MISMATCH);
        String newLog = output.getAll().substring(logOffset);
        assertThat(newLog).contains("reason=REQUEST_MISMATCH");
        assertThat(newLog).doesNotContain(originalId, changedId);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(legStatus(s.paymentId())).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(cancelEntries()).isZero();
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PENDING");

        failureRecorder.record(claimed, failure.orElseThrow());

        Map<String, Object> recorded = taskRow(s.attemptId());
        assertThat(recorded.get("apply_failure_count")).isEqualTo(1);
        assertThat(recorded.get("last_failure")).isEqualTo("REQUEST_MISMATCH");
        assertThat(recorded.get("state")).isEqualTo("PENDING");
        assertThat(output.getAll().substring(logOffset)).doesNotContain(originalId, changedId);
    }

    @Test
    void conflictWarnsAgainOnReentryAfterOtherOutcome(CapturedOutput output) {
        PreparedCancelState s = prepareCancel("O-7017");
        assertThat(mockGateway.cancelStatus("OTHER-CANCEL-7017", authorizationExtTxId(s.paymentId()), AMOUNT,
                testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofMinutes(6));
        String warn = "취소 조회 충돌";

        worker.runOnce(OWNER);
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(countOccurrences(output.getAll(), warn)).isEqualTo(1);

        testTime.advance(Duration.ofMinutes(6));
        worker.runOnce(OWNER);
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(countOccurrences(output.getAll(), warn)).isEqualTo(1);

        testTime.advance(Duration.ofMinutes(6));
        doReturn(new CancellationInquiryResult.Failed("timeout")).doCallRealMethod().when(gateway)
                .inquireCancellation(any());
        worker.runOnce(OWNER);
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("INQUIRY_FAILED");
        assertThat(countOccurrences(output.getAll(), warn)).isEqualTo(1);

        testTime.advance(Duration.ofMinutes(6));
        worker.runOnce(OWNER);
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(countOccurrences(output.getAll(), warn)).isEqualTo(2);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PENDING");
        assertThat(taskRow(s.attemptId()).get("apply_failure_count")).isEqualTo(0);
    }

    @Test
    void conflictWarnIsNotLoggedWhenTransactionRollsBack(CapturedOutput output) {
        PreparedCancelState s = prepareCancel("O-7018");
        assertThat(mockGateway.cancelStatus("OTHER-CANCEL-7018", authorizationExtTxId(s.paymentId()), AMOUNT,
                testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofMinutes(6));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        CancellationInquiryResult result = handler.inquire(claimed);
        assertThat(result).isInstanceOf(CancellationInquiryResult.Conflict.class);
        Map<String, Object> before = taskRow(s.attemptId());
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        // 반영기는 바깥 트랜잭션에 합류한다. 충돌 재예약과 afterCommit 등록이 끝난 뒤 바깥에서 롤백시킨다
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            int before0 = TransactionSynchronizationManager.getSynchronizations().size();
            handler.apply(claimed, result);
            // 콜백이 실제로 등록된 뒤에만 롤백시켜, 롤백 시 WARN이 남지 않는다는 검증이 의미를 갖는다
            assertThat(TransactionSynchronizationManager.getSynchronizations().size()).isGreaterThan(before0);
            throw new IllegalStateException("롤백 유도");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(countOccurrences(output.getAll(), "취소 조회 충돌")).isZero();
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
    }

    @Test
    void mixedTasksAreEachAppliedOnce() throws Exception {
        int each = 4;
        for (int i = 0; i < each; i++) {
            authorizeAtGateway(prepareSending("O-A" + i, "token"));
            prepareCanceledAtGateway("O-C" + i);
        }
        long authorizeEntriesBefore = count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'");
        testTime.advance(Duration.ofSeconds(10));
        ConcurrentLinkedQueue<String> requestIds = new ConcurrentLinkedQueue<>();
        AtomicBoolean firstTaken = new AtomicBoolean();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch otherEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        // 첫 조회(유형 무관)만 멈춰 두 작업자의 조회 구간을 실제로 겹친다. 실제 결제사 조회는 그대로 수행한다
        doAnswer(invocation -> {
            requestIds.add(((InquiryRequest) invocation.getArgument(0)).merchantRequestId());
            pauseFirst(firstTaken, firstEntered, otherEntered, releaseFirst);
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());
        doAnswer(invocation -> {
            requestIds.add(((CancellationInquiryRequest) invocation.getArgument(0)).merchantRequestId());
            pauseFirst(firstTaken, firstEntered, otherEntered, releaseFirst);
            return invocation.callRealMethod();
        }).when(gateway).inquireCancellation(any());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = pool.submit(() -> worker.runOnce("worker-a"));
            assertThat(firstEntered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            Future<Integer> b = pool.submit(() -> worker.runOnce("worker-b"));
            // A가 멈춘 채로 B가 다른 요청의 조회에 들어갔음을 확인한 뒤 A를 푼다
            assertThat(otherEntered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(requestIds).hasSizeGreaterThanOrEqualTo(2).doesNotHaveDuplicates();
            releaseFirst.countDown();

            int countA = a.get(WAIT_SECONDS, TimeUnit.SECONDS);
            int countB = b.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(countA).isGreaterThanOrEqualTo(1);
            assertThat(countB).isGreaterThanOrEqualTo(1);
            assertThat(countA + countB).isEqualTo(each * 2);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }

        assertThat(requestIds).hasSize(each * 2).doesNotHaveDuplicates();
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(each);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(each);
        assertThat(cancelEntries()).isEqualTo(each);
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'"))
                .isEqualTo(authorizeEntriesBefore + each);
        assertThat(count("SELECT COUNT(*) FROM payment WHERE status = 'CANCELED'")).isEqualTo(each);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state <> 'DONE'")).isZero();
    }

    private static void pauseFirst(AtomicBoolean firstTaken, CountDownLatch firstEntered,
            CountDownLatch otherEntered, CountDownLatch releaseFirst) throws InterruptedException {
        if (firstTaken.compareAndSet(false, true)) {
            firstEntered.countDown();
            assertThat(releaseFirst.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } else {
            otherEntered.countDown();
        }
    }

    @Test
    void cancelAlertMentionsCancellation(CapturedOutput output) {
        PreparedCancelState s = prepareCancel("O-7011");
        testTime.advance(Duration.ofMinutes(31));
        // 기한 안의 미기록이어도 장기 미확정 알림은 선점 때 판단한다(결과와 무관)
        doReturn(new CancellationInquiryResult.NotFound()).when(gateway).inquireCancellation(any());

        worker.runOnce(OWNER);
        testTime.advance(Duration.ofMinutes(10));
        worker.runOnce(OWNER);

        String all = output.getAll();
        assertThat(countOccurrences(all, "취소 결과가 장기 미확정입니다")).isEqualTo(1);
        assertThat(all).doesNotContain("승인 결과가 장기 미확정");
        String alertLine = all.lines().filter(l -> l.contains("장기 미확정")).findFirst().orElseThrow();
        assertThat(alertLine).contains("paymentId=" + s.paymentId(), "attemptId=" + s.attemptId(),
                "lastOutcome=NONE");
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(2);
    }
}
