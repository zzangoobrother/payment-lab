package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.PreparedCancel;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.TestCallers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 보상 취소 전송 작업자와 조회 경로의 RECOVERING 분기(설계 5.7 보상 전송·상한). */
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class CompensationRecoveryTest extends CompensationScenarios {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private List<RecoveryHandler<?>> handlers;
    @Autowired
    private CancelPreparation cancelPreparation;
    @Autowired
    private CompensationCancelHandler sendHandler;
    @MockitoSpyBean
    private PaymentEntryRepository entries;

    /** 요청은 결제사에 닿지만 앱은 응답을 받지 못한다. */
    private void loseSendResponse() {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new CancelResult.Unknown("test");
        }).when(gateway).cancel(any());
    }

    /** 요청이 결제사에 닿지 않았고 앱은 결과를 모른다. */
    private void neverDeliverSend() {
        doReturn(new CancelResult.Unknown("test")).when(gateway).cancel(any());
    }

    private void parkSendByApplyRollbacks() {
        var delegate = mockingDetails(entries).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            delegate.answer(invocation);
            throw new TransientDataAccessResourceException("반영 중 일시 오류");
        }).when(entries).saveAndFlush(any());

        for (Duration wait : List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15))) {
            testTime.advance(wait);
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        }
    }

    /** 보상 전송 응답이 유실되고 뒤이은 조회가 거절을 확인한다. */
    private void loseSendResponseThenReject(Started s) {
        mockGateway.armCancellationFault(authorizationExtTxId(s.paymentId()), "REJECT", 0);
        loseSendResponse();
        worker.runOnce(OWNER);
        assertHandedOverToInquiry(s);
        testTime.advance(Duration.ofSeconds(5));
        worker.runOnce(OWNER);
    }

    // 운영자 재시도 제한(설계 5.7)

    /** 409이며 작업·감사 로그가 그대로이고, 이후에도 결제사로 더 보내지 않는다. */
    private void assertRetryRefused(long attemptId, String taskType) throws Exception {
        Map<String, Object> before = task(attemptId, taskType);
        long sends = mockGateway.stats().cancelCalls();

        mockMvc.perform(post("/v1/ops/recovery-tasks/" + before.get("id") + "/retry")
                        .header("X-Ops-Token", OPS_TOKEN)
                        .header("X-Operator-Id", "op-kim"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPS_RETRY_NOT_ALLOWED"));

        assertThat(task(attemptId, taskType)).isEqualTo(before);
        assertThat(count("SELECT COUNT(*) FROM ops_audit_log")).isZero();
        testTime.advance(Duration.ofMinutes(10));
        assertThat(worker.runOnce(OWNER)).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(sends);
    }

    @Test
    void retryOfCompensationSendTaskIs409() throws Exception {
        Started s = startCompensation("R-1");
        mockGateway.armCancellationFault(authorizationExtTxId(s.paymentId()), "REJECT", 0);
        worker.runOnce(OWNER);
        assertThat(task(s.attemptId(), SEND).get("state")).isEqualTo("PARKED");

        assertRetryRefused(s.attemptId(), SEND);
    }

    /** Attempt가 아직 SENDING이어도 전송 작업의 재시도는 카드 취소 재전송이라 거부한다. */
    /**
     * 첫 전송을 기다리는 PENDING 작업도 거부한다. next_run_at이 요청 시각과 같은 경계에서는 retryNow가 아무것도
     * 바꾸지 않아 이전에는 200이었다.
     */
    @Test
    void retryOfPendingCompensationSendTaskIs409() throws Exception {
        Started s = startCompensation("R-4");
        Map<String, Object> before = task(s.attemptId(), SEND);
        assertThat(before.get("state")).isEqualTo("PENDING");
        assertThat(instant(before, "next_run_at")).isEqualTo(testTime.now());
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");

        mockMvc.perform(post("/v1/ops/recovery-tasks/" + before.get("id") + "/retry")
                        .header("X-Ops-Token", OPS_TOKEN)
                        .header("X-Operator-Id", "op-kim"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPS_RETRY_NOT_ALLOWED"));

        assertThat(task(s.attemptId(), SEND)).isEqualTo(before);
        assertThat(count("SELECT COUNT(*) FROM ops_audit_log")).isZero();
        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
    }

    @Test
    void retryOfCompensationSendTaskWithOpenAttemptIs409() throws Exception {
        Started s = startCompensation("R-2");
        parkSendByApplyRollbacks();
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");

        assertRetryRefused(s.attemptId(), SEND);
    }

    @Test
    void retryOfInquiryTaskWithResolvedAttemptIs409() throws Exception {
        Started s = startCompensation("R-3");
        loseSendResponseThenReject(s);
        assertThat(attemptStatus(s.attemptId())).isEqualTo("REJECTED");

        assertRetryRefused(s.attemptId(), INQUIRE);
    }

    @Test
    void sendHandlerIsRegisteredWithOtherHandlers() {
        assertThat(handlers).extracting(RecoveryHandler::taskType)
                .containsExactlyInAnyOrder("INQUIRE_AUTHORIZATION", INQUIRE, SEND);
    }

    @Test
    void compensationCancelSucceedsAndPaymentFails() throws Exception {
        Started s = startCompensation("P-6S");
        AtomicBoolean transactionActive = new AtomicBoolean(true);
        doAnswer(invocation -> {
            transactionActive.set(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(gateway).cancel(any());

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertCompensated(s, s.attemptId());
        assertThat(count("SELECT canceled_amount FROM payment_leg WHERE payment_id = ? AND method = 'CARD'",
                s.paymentId())).isEqualTo(CARD);
        assertThat(task(s.attemptId(), SEND).get("state")).isEqualTo("DONE");
        assertThat(taskCount(INQUIRE)).isZero();
        assertThat(transactionActive).isFalse();
        ArgumentCaptor<CancellationRequest> request = ArgumentCaptor.forClass(CancellationRequest.class);
        verify(gateway).cancel(request.capture());
        Map<String, Object> attempt = jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?",
                s.attemptId());
        assertThat(request.getValue()).isEqualTo(new CancellationRequest((String) attempt.get("provider"),
                s.requestId(), authorizationExtTxId(s.paymentId()), Money.won(CARD),
                instant(attempt, "created_at")));
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().canceledCount()).isEqualTo(1);
    }

    @Test
    void directRejectionParksWithoutResend(CapturedOutput output) throws Exception {
        Started s = startCompensation("P-6D");
        mockGateway.armCancellationFault(authorizationExtTxId(s.paymentId()), "REJECT", 0);

        worker.runOnce(OWNER);

        assertRejectedAndParked(s, SEND, output);
        for (int i = 0; i < 3; i++) {
            testTime.advance(Duration.ofMinutes(10));
            assertThat(worker.runOnce(OWNER)).isZero();
        }
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                        .header("Idempotency-Key", "K2-P-6D")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"orderRef":"P-6D","channel":"ONLINE","authToken":"mock-approve",
                                 "legs":[{"method":"CARD","amount":80000},{"method":"POINT","amount":20000}]}"""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_ALREADY_HAS_ACTIVE_PAYMENT"));
    }

    private void assertRejectedAndParked(Started s, String taskType, CapturedOutput output) {
        assertThat(attemptStatus(s.attemptId())).isEqualTo("REJECTED");
        assertThat(cardLegStatus()).isEqualTo("APPROVED");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        Map<String, Object> task = task(s.attemptId(), taskType);
        assertThat(task.get("state")).isEqualTo("PARKED");
        assertThat(task.get("last_outcome")).isEqualTo("COMPENSATION_REJECTED");
        assertThat(task.get("parked_at")).isNotNull();
        assertThat(task.get("lease_owner")).isNull();
        assertThat(cancelAttemptIds()).hasSize(1);
        assertThat(cancelEntries()).isZero();
        assertThat(lines(output.getAll(), "보상 취소가 거절되어")).isEqualTo(1);
        assertThat(output.getAll().lines().filter(line -> line.contains("보상 취소가 거절되어")).findFirst()
                .orElseThrow()).contains("WARN").doesNotContain("80000", "80,000",
                        authorizationExtTxId(s.paymentId()));
        assertPointRowsUnchanged(s);
    }

    @Test
    void lostSendResponseThenInquiryRejectedParks(CapturedOutput output) {
        Started s = startCompensation("P-6L");
        loseSendResponseThenReject(s);

        assertRejectedAndParked(s, INQUIRE, output);
        testTime.advance(Duration.ofMinutes(10));
        assertThat(worker.runOnce(OWNER)).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    /** 전송 결과가 미확정이면 SEND는 끝나고 같은 Attempt의 조회 작업이 5초 뒤로 생긴다. */
    private void assertHandedOverToInquiry(Started s) {
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        assertThat(cardLegStatus()).isEqualTo("CANCELING");
        assertThat(task(s.attemptId(), SEND).get("state")).isEqualTo("DONE");
        Map<String, Object> inquiry = task(s.attemptId(), INQUIRE);
        assertThat(inquiry.get("state")).isEqualTo("PENDING");
        assertThat(instant(inquiry, "next_run_at")).isEqualTo(testTime.now().plusSeconds(5));
        Map<String, Object> attempt = jdbcTemplate.queryForMap("SELECT * FROM payment_attempt WHERE id = ?",
                s.attemptId());
        assertThat(attempt.get("next_check_at")).isEqualTo(inquiry.get("next_run_at"));
        assertThat(cancelEntries()).isZero();
        assertPointRowsUnchanged(s);
    }

    @Test
    void lostSendResponseThenInquiryCanceledFails() {
        Started s = startCompensation("P-7");
        // 결제사는 저장한 뒤 앱 read timeout(2초)을 넘겨 응답한다
        mockGateway.armCancellationFault(authorizationExtTxId(s.paymentId()), "DELAY_AFTER_SAVE", 3_000);

        worker.runOnce(OWNER);

        assertHandedOverToInquiry(s);
        testTime.advance(Duration.ofSeconds(5));
        worker.runOnce(OWNER);

        assertCompensated(s, s.attemptId());
        assertThat(task(s.attemptId(), INQUIRE).get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(1);
    }

    @Test
    void sendAmountMismatchHandsOverToInquiry(CapturedOutput output) {
        Started s = startCompensation("P-6M");
        doReturn(new CancelResult.Canceled("A-C-wrong", Money.won(79_123))).when(gateway).cancel(any());

        worker.runOnce(OWNER);

        assertHandedOverToInquiry(s);
        assertThat(lines(output.getAll(), "보상 취소 금액 불일치")).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain("79123", "79,123", "A-C-wrong");
    }

    @Test
    void repeatedNotProcessedIsCappedAtThreeAttempts(CapturedOutput output) throws Exception {
        Started s = startCompensation("P-7a");
        Duration[] delays = {Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15)};
        for (int no = 1; no <= 3; no++) {
            List<Long> attempts = cancelAttemptIds();
            assertThat(attempts).hasSize(no);
            long attemptId = attempts.getLast();
            if (no > 1) {
                // 직전 Attempt를 닫은 시각 + 지연 전에는 보내지 않는다
                testTime.advance(delays[no - 1].minusSeconds(1));
                assertThat(worker.runOnce(OWNER)).isZero();
                testTime.advance(Duration.ofSeconds(1));
            }
            mockGateway.armCancellationFault(authorizationExtTxId(s.paymentId()), "DROP_BEFORE_SAVE", 0);
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
            assertThat(mockGateway.stats().cancelCalls()).isEqualTo(no);
            assertThat(attemptStatus(attemptId)).isEqualTo("UNKNOWN");

            testTime.advance(Duration.ofMinutes(6));
            Instant closedAt = testTime.now();
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);

            assertThat(jdbcTemplate.queryForMap(
                    "SELECT status, not_sent_reason FROM payment_attempt WHERE id = ?", attemptId))
                    .containsEntry("status", "NOT_SENT")
                    .containsEntry("not_sent_reason", "CONFIRMED_NOT_PROCESSED");
            assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
            assertThat(cardLegStatus()).isEqualTo("CANCELING");
            if (no < 3) {
                long nextId = cancelAttemptIds().getLast();
                assertThat(nextId).isNotEqualTo(attemptId);
                assertThat(attemptStatus(nextId)).isEqualTo("SENDING");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT active_attempt_id FROM payment_leg WHERE method = 'CARD'", Long.class))
                        .isEqualTo(nextId);
                assertThat(instant(task(nextId, SEND), "next_run_at")).isEqualTo(closedAt.plus(delays[no]));
                assertThat(task(attemptId, INQUIRE).get("state")).isEqualTo("DONE");
            } else {
                Map<String, Object> last = task(attemptId, INQUIRE);
                assertThat(last.get("state")).isEqualTo("PARKED");
                assertThat(last.get("last_outcome")).isEqualTo("COMPENSATION_EXHAUSTED");
            }
        }
        assertRetryRefused(cancelAttemptIds().getLast(), INQUIRE);
        assertThat(cancelAttemptIds()).hasSize(3).extracting(this::requestId).doesNotHaveDuplicates();
        assertThat(taskCount(SEND)).isEqualTo(3);
        testTime.advance(Duration.ofHours(1));
        assertThat(worker.runOnce(OWNER)).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(3);
        assertThat(mockGateway.stats().canceledCount()).isZero();
        assertThat(cancelEntries()).isZero();
        assertThat(lines(output.getAll(), "보상 취소 시도 상한")).isEqualTo(1);
        assertPointRowsUnchanged(s);
    }

    @Test
    void pendingAndNotFoundDoNotCreateNewAttempt() {
        Started s = startCompensation("P-7b");
        neverDeliverSend();
        worker.runOnce(OWNER);
        doReturn(new CancellationInquiryResult.NotFound(), new CancellationInquiryResult.Pending(),
                new CancellationInquiryResult.Failed("timeout"), new CancellationInquiryResult.Conflict(),
                new CancellationInquiryResult.Canceled("A-C-wrong", Money.won(79_123)),
                new CancellationInquiryResult.Rejected("R", Money.won(79_123)))
                .when(gateway).inquireCancellation(any());

        for (String outcome : List.of("NOT_FOUND", "PENDING", "INQUIRY_FAILED", "CANCEL_CONFLICT",
                "AMOUNT_MISMATCH", "AMOUNT_MISMATCH")) {
            testTime.advance(Duration.ofMinutes(10));
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
            Map<String, Object> inquiry = task(s.attemptId(), INQUIRE);
            assertThat(inquiry.get("last_outcome")).isEqualTo(outcome);
            assertThat(inquiry.get("state")).isEqualTo("PENDING");
            assertThat(inquiry.get("apply_failure_count")).isEqualTo(0);
            assertThat(cancelAttemptIds()).containsExactly(s.attemptId());
            assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
            assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        }
        assertThat(taskCount(SEND)).isEqualTo(1);
        verify(gateway).cancel(any());
        assertPointRowsUnchanged(s);
    }

    // 전송 직전 가드(계획 리뷰 P1-1): 모두 결제사 취소 호출 0

    private void assertNotSentWithFailure(long attemptId, String failure) {
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        Map<String, Object> task = task(attemptId, SEND);
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("apply_failure_count")).isEqualTo(1);
        assertThat(task.get("last_failure")).isEqualTo(failure);
        assertThat(cancelEntries()).isZero();
    }

    @Test
    void sendSkippedWhenPaymentNotRecovering() {
        Started s = startCompensation("G-1");
        jdbcTemplate.update("UPDATE payment SET status = 'FAILED' WHERE id = ?", s.paymentId());

        assertNotSentWithFailure(s.attemptId(), "PAYMENT_OR_LEG_NOT_OPEN");
    }

    @Test
    void sendSkippedWhenAttemptNotActive() {
        Started s = startCompensation("G-2");
        jdbcTemplate.update("""
                UPDATE payment_leg SET active_attempt_id =
                    (SELECT id FROM payment_attempt WHERE operation = 'AUTHORIZE')
                WHERE method = 'CARD'""");

        assertNotSentWithFailure(s.attemptId(), "MEMBERSHIP_MISMATCH");
    }

    @Test
    void sendSkippedWhenAttemptAlreadyResolved() {
        Started s = startCompensation("G-3");
        jdbcTemplate.update(
                "UPDATE payment_attempt SET status = 'REJECTED', lease_until = NULL WHERE id = ?", s.attemptId());
        assertNotSentWithFailure(s.attemptId(), "ATTEMPT_RESOLVED");

        // UNKNOWN은 이미 조회 경로의 대상이라 다시 보내지 않는다
        jdbcTemplate.update("UPDATE payment_attempt SET status = 'UNKNOWN', next_check_at = created_at WHERE id = ?",
                s.attemptId());
        testTime.advance(Duration.ofSeconds(5));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(task(s.attemptId(), SEND).get("apply_failure_count")).isEqualTo(2);
        assertThat(task(s.attemptId(), SEND).get("last_failure")).isEqualTo("ATTEMPT_RESOLVED");
    }

    @Test
    void sendSkippedWhenOriginalTransactionChanged() {
        Started s = startCompensation("G-6");
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        jdbcTemplate.update("UPDATE payment_attempt SET ext_tx_id = 'CHANGED' WHERE operation = 'AUTHORIZE'");

        CompensationSend result = sendHandler.inquire(claimed);

        assertThat(sendHandler.apply(claimed, result))
                .contains(ApplyFailure.REQUEST_MISMATCH);
        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
    }

    @Test
    void sendSkippedWhenLeaseLost() {
        Started s = startCompensation("G-4");
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        testTime.advance(Duration.ofSeconds(31));
        claimer.claimNext("worker-b").orElseThrow();
        Map<String, Object> before = task(s.attemptId(), SEND);

        CompensationSend result = sendHandler.inquire(a);

        assertThat(result).isInstanceOf(CompensationSend.Skipped.class);
        assertThat(sendHandler.apply(a, result)).isEmpty();
        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(task(s.attemptId(), SEND)).isEqualTo(before);
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
    }

    @Test
    void sendTaskLinkedToCustomerCancelAttemptIsNotSent() {
        long paymentId = paidPayment("G-5");
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "C-G-5", paymentId));
        jdbcTemplate.update("""
                INSERT INTO recovery_task (attempt_id, task_type, state, retry_count, next_run_at, version,
                    created_at, updated_at)
                SELECT id, 'SEND_COMPENSATION_CANCEL', 'PENDING', 0, created_at, 0, created_at, created_at
                FROM payment_attempt WHERE id = ?""", prepared.cancelAttemptId());

        assertNotSentWithFailure(prepared.cancelAttemptId(), "PAYMENT_OR_LEG_NOT_OPEN");

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
    }

    /** 원장이 가리키는 원승인이 어긋난 경우는 모두 REQUEST_MISMATCH로 막는다. */
    @Test
    void sendSkippedWhenAuthorizationEntryIsCrossLinkedBeforeClaim() throws Exception {
        // B는 A와 결제사·카드 금액이 같은 정상 승인 결제다
        long paymentB = paidPayment("X-B");
        String extTxIdB = authorizationExtTxId(paymentB);
        Started a = startCompensation("X-A");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(DISTINCT provider) FROM payment_attempt WHERE operation = 'AUTHORIZE'""", Long.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.update("""
                UPDATE payment_entry SET attempt_id =
                    (SELECT t.id FROM payment_attempt t JOIN payment_leg l ON l.id = t.leg_id
                     WHERE l.payment_id = ? AND t.operation = 'AUTHORIZE')
                WHERE action = 'AUTHORIZE' AND leg_id =
                    (SELECT id FROM payment_leg WHERE payment_id = ? AND method = 'CARD')""",
                paymentB, a.paymentId())).isEqualTo(1);

        assertNotSentWithFailure(a.attemptId(), "REQUEST_MISMATCH");

        assertThat(mockCancellationsOfOriginal(extTxIdB)).isEmpty();
        assertThat(paymentStatus(a.paymentId())).isEqualTo("RECOVERING");
        assertThat(paymentStatus(paymentB)).isEqualTo("PAID");
        assertThat(legStatus(paymentB)).isEqualTo("APPROVED");
    }

    private List<Map<String, Object>> mockCancellationsOfOriginal(String originalExtTxId) throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                PreparedStatement statement = connection
                        .prepareStatement("SELECT status FROM mock_cancellation WHERE original_ext_tx_id = ?")) {
            statement.setString(1, originalExtTxId);
            return readRows(statement.executeQuery());
        }
    }

    @Test
    void sendSkippedWhenProviderDiffersFromOriginal() {
        Started s = startCompensation("G-7");
        jdbcTemplate.update("UPDATE payment_attempt SET provider = 'B' WHERE id = ?", s.attemptId());

        assertNotSentWithFailure(s.attemptId(), "REQUEST_MISMATCH");
    }

    @Test
    void sendSkippedWhenLedgerSourceRefDiffers() {
        Started s = startCompensation("G-8");
        jdbcTemplate.update("UPDATE payment_entry SET source_ref = 'A:other' WHERE action = 'AUTHORIZE'");

        assertNotSentWithFailure(s.attemptId(), "REQUEST_MISMATCH");
    }

    @Test
    void sendSkippedWhenLedgerAmountDiffers() {
        Started s = startCompensation("G-9");
        jdbcTemplate.update("UPDATE payment_entry SET amount = amount - 1 WHERE action = 'AUTHORIZE'");

        assertNotSentWithFailure(s.attemptId(), "REQUEST_MISMATCH");
    }

    @Test
    void sendSkippedWhenCompensationAmountDiffers() {
        Started s = startCompensation("G-10");
        jdbcTemplate.update("UPDATE payment_attempt SET amount = amount - 1 WHERE id = ?", s.attemptId());

        assertNotSentWithFailure(s.attemptId(), "REQUEST_MISMATCH");
    }

    @Test
    void sendSkippedWhenLegIsNotCard() {
        Started s = startCompensation("G-11");
        // (payment_id, method) 유일 제약 때문에 POINT Leg를 먼저 비켜 놓는다
        jdbcTemplate.update("UPDATE payment_leg SET method = 'OTHER' WHERE method = 'POINT'");
        jdbcTemplate.update("UPDATE payment_leg SET method = 'POINT' WHERE method = 'CARD'");

        assertNotSentWithFailure(s.attemptId(), "MEMBERSHIP_MISMATCH");
    }

    @Test
    void sentResultIsNotAppliedWhenLedgerChangesBeforeApply() {
        Started s = startCompensation("G-12");
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        CompensationSend result = sendHandler.inquire(claimed);
        jdbcTemplate.update("UPDATE payment_entry SET source_ref = 'A:other' WHERE action = 'AUTHORIZE'");

        assertThat(sendHandler.apply(claimed, result)).contains(ApplyFailure.REQUEST_MISMATCH);

        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        assertThat(cancelEntries()).isZero();
    }

    // 전송 뒤 장애(계획 리뷰 P2-4)

    @Test
    void applyRollbackAfterSuccessfulCancelResendsSameRequest() throws Exception {
        Started s = startCompensation("F-1");
        var delegate = mockingDetails(entries).getMockCreationSettings().getDefaultAnswer();
        AtomicInteger saves = new AtomicInteger();
        // 첫 반영은 CANCEL 원장까지 쓴 뒤 실패해 전체가 롤백된다
        doAnswer(invocation -> {
            Object saved = delegate.answer(invocation);
            if (saves.incrementAndGet() == 1) {
                throw new TransientDataAccessResourceException("반영 중 일시 오류");
            }
            return saved;
        }).when(entries).saveAndFlush(any());

        worker.runOnce(OWNER);

        assertThat(cancelEntries()).isZero();
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        assertThat(task(s.attemptId(), SEND).get("last_failure")).isEqualTo("APPLY_ROLLBACK");
        testTime.advance(Duration.ofSeconds(5));
        worker.runOnce(OWNER);

        ArgumentCaptor<CancellationRequest> requests = ArgumentCaptor.forClass(CancellationRequest.class);
        verify(gateway, times(2)).cancel(requests.capture());
        assertThat(requests.getAllValues().get(1)).isEqualTo(requests.getAllValues().get(0));
        assertThat(cancelAttemptIds()).containsExactly(s.attemptId());
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(2);
        assertThat(mockGateway.stats().canceledCount()).isEqualTo(1);
        assertThat(mockCancellations(s.requestId())).hasSize(1);
        assertCompensated(s, s.attemptId());
    }

    @Test
    void sendTaskParkedAfterRepeatedApplyRollbacksStopsSending() throws Exception {
        Started s = startCompensation("F-6");
        parkSendByApplyRollbacks();

        Map<String, Object> send = task(s.attemptId(), SEND);
        assertThat(send.get("state")).isEqualTo("PARKED");
        assertThat(send.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("RECOVERING");
        assertThat(cardLegStatus()).isEqualTo("CANCELING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(taskCount(INQUIRE)).isZero();
        assertThat(cancelEntries()).isZero();
        assertThat(mockGateway.stats().canceledCount()).isEqualTo(1);
        assertThat(mockCancellations(s.requestId())).hasSize(1);
        for (int i = 0; i < 3; i++) {
            testTime.advance(Duration.ofMinutes(10));
            assertThat(worker.runOnce(OWNER)).isZero();
        }
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(3);
        assertPointRowsUnchanged(s);
    }

    @Test
    void leaseExpiryAfterSendAllowsResendWithoutDoubleEffect() throws Exception {
        Started s = startCompensation("F-2");
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        sendHandler.inquire(a);
        testTime.advance(Duration.ofSeconds(31));

        assertThat(worker.runOnce("worker-b")).isEqualTo(1);

        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(2);
        assertThat(mockGateway.stats().canceledCount()).isEqualTo(1);
        assertThat(mockCancellations(s.requestId())).hasSize(1);
        assertCompensated(s, s.attemptId());
    }

    @Test
    void lateResultOfPreviousWorkerIsDiscarded(CapturedOutput output) {
        Started s = startCompensation("F-3");
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        CompensationSend resultOfA = sendHandler.inquire(a);
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask b = claimer.claimNext("worker-b").orElseThrow();
        Map<String, Object> before = task(s.attemptId(), SEND);

        assertThat(sendHandler.apply(a, resultOfA)).isEmpty();

        assertThat(output.getAll()).contains("reason=VERSION_CHANGED");
        assertThat(task(s.attemptId(), SEND)).isEqualTo(before);
        assertThat(cancelEntries()).isZero();
        assertThat(sendHandler.apply(b, sendHandler.inquire(b))).isEmpty();
        assertThat(sendHandler.apply(a, resultOfA)).isEmpty();
        assertCompensated(s, s.attemptId());
    }

    @Test
    void failureBetweenSendCompletionAndInquiryCreationRollsBackBoth() {
        Started s = startCompensation("F-4");
        neverDeliverSend();
        doThrow(new TransientDataAccessResourceException("조회 작업 생성 중 일시 오류")).when(tasks).save(any());

        worker.runOnce(OWNER);

        Map<String, Object> send = task(s.attemptId(), SEND);
        assertThat(send.get("state")).isEqualTo("PENDING");
        assertThat(send.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
        assertThat(taskCount(INQUIRE)).isZero();
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertPointRowsUnchanged(s);
    }

    @Test
    void failureWhileSchedulingRetryRollsBackNotSent() {
        Started s = startCompensation("F-5");
        neverDeliverSend();
        worker.runOnce(OWNER);
        testTime.advance(Duration.ofMinutes(6));
        doThrow(new TransientDataAccessResourceException("전송 작업 생성 중 일시 오류")).when(tasks).save(any());

        worker.runOnce(OWNER);

        assertThat(cancelAttemptIds()).containsExactly(s.attemptId());
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(task(s.attemptId(), INQUIRE).get("state")).isEqualTo("PENDING");
        assertThat(task(s.attemptId(), INQUIRE).get("last_failure")).isEqualTo("APPLY_ROLLBACK");
        assertThat(taskCount(SEND)).isEqualTo(1);
    }
}
