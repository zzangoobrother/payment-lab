package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.CompensationPolicy;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.recovery.application.ClaimedTask;
import com.paymentlab.recovery.application.RecoveryApplier;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 카드 승인 뒤 포인트를 확정할 수 없을 때의 보상 시작(설계 5.7 처리 1~6). 포인트 불일치는 카드 결과를 반영하기 직전에
 * SQL로 주입한다. 복구 작업자는 돌리지 않으므로 보상 전송 작업은 PENDING으로 남는다.
 */
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class CompensationStartTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;
    /** 손상시키지 않는 다른 회원. */
    private static final long OTHER_MEMBER_ID = 2L;
    private static final long TOTAL = 100_000;
    private static final long POINT = 20_000;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private RecoveryApplier recoveryApplier;
    @Autowired
    private CompensationPolicy compensationPolicy;
    @Autowired
    private PaymentCompletion completion;
    @MockitoSpyBean
    private RecoveryTaskRepository tasks;

    /** 손상을 주입한 직후의 포인트 상태. */
    private final AtomicReference<PointInvariants.Snapshot> injected = new AtomicReference<>();

    private void prepareOrder(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, TOTAL);
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofDays(30)));
        testPoints.earn(OTHER_MEMBER_ID, 10_000, testTime.now().plus(Duration.ofDays(30)));
    }

    private ResultActions requestPay(String orderRef) throws Exception {
        return requestPay(orderRef, "K-" + orderRef);
    }

    private ResultActions requestPay(String orderRef, String idempotencyKey) throws Exception {
        return mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"orderRef":"%s","channel":"ONLINE","authToken":"mock-approve",
                         "legs":[{"method":"CARD","amount":80000},{"method":"POINT","amount":20000}]}"""
                        .formatted(orderRef)));
    }

    private void corrupt(Runnable injection) {
        injection.run();
        injected.set(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID));
    }

    private void corruptBeforeApply(Runnable injection) {
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            corrupt(injection);
            return result;
        }).when(gateway).authorize(any());
    }

    private void releaseConsistently() {
        jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED' WHERE member_id = ?", MEMBER_ID);
        jdbcTemplate.update("UPDATE point_account SET reserved = reserved - ? WHERE member_id = ?", POINT, MEMBER_ID);
        jdbcTemplate.update("UPDATE point_lot SET reserved = reserved - ? WHERE member_id = ?", POINT, MEMBER_ID);
    }

    private void corruptReservationAmount() {
        jdbcTemplate.update("UPDATE point_reservation SET amount = amount - 1 WHERE member_id = ?", MEMBER_ID);
    }

    private void corruptAllocationAmount() {
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = amount - 1");
    }

    private long paymentId() {
        return jdbcTemplate.queryForObject("SELECT id FROM payment", Long.class);
    }

    private long legId(String method) {
        return jdbcTemplate.queryForObject("SELECT id FROM payment_leg WHERE method = ?", Long.class, method);
    }

    private String legStatusOf(String method) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE method = ?", String.class, method);
    }

    /** 카드 승인 기록은 남고, 결제는 RECOVERING이며, 보상 취소 시도와 전송 작업이 함께 커밋됐다. */
    private void assertCompensationStarted() {
        long cardLegId = legId("CARD");
        assertThat(paymentStatus(paymentId())).isEqualTo("RECOVERING");
        assertThat(legStatusOf("CARD")).isEqualTo("CANCELING");
        assertThat(legStatusOf("POINT")).isEqualTo("FAILED");

        Map<String, Object> authorization = jdbcTemplate.queryForMap(
                "SELECT * FROM payment_attempt WHERE operation = 'AUTHORIZE'");
        assertThat(authorization.get("status")).isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForList("SELECT action, leg_id, attempt_id, amount FROM payment_entry"))
                .singleElement()
                .satisfies(entry -> assertThat(entry.values()).containsExactly("AUTHORIZE", cardLegId,
                        authorization.get("id"), 80_000L));

        Map<String, Object> compensation = jdbcTemplate.queryForMap(
                "SELECT * FROM payment_attempt WHERE operation = 'CANCEL'");
        assertThat(compensation)
                .containsEntry("status", "SENDING")
                .containsEntry("leg_id", cardLegId)
                .containsEntry("attempt_no", 1)
                .containsEntry("provider", authorization.get("provider"))
                .containsEntry("amount", 80_000L);
        assertThat(compensation.get("merchant_request_id")).isNotEqualTo(authorization.get("merchant_request_id"));
        assertThat(jdbcTemplate.queryForObject("SELECT active_attempt_id FROM payment_leg WHERE id = ?", Long.class,
                cardLegId)).isEqualTo(compensation.get("id"));

        List<Map<String, Object>> tasks = jdbcTemplate.queryForList("SELECT * FROM recovery_task ORDER BY id");
        assertThat(tasks).hasSize(2);
        assertThat(tasks.get(0))
                .containsEntry("task_type", "INQUIRE_AUTHORIZATION")
                .containsEntry("state", "DONE");
        assertThat(tasks.get(1))
                .containsEntry("task_type", "SEND_COMPENSATION_CANCEL")
                .containsEntry("state", "PENDING")
                .containsEntry("attempt_id", compensation.get("id"))
                .containsEntry("retry_count", 0);
        assertThat(tasks.get(1).get("next_run_at")).isEqualTo(compensation.get("created_at"));

        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isZero();
        // 보상은 작업자가 보낸다. 반영 트랜잭션은 결제사를 부르지 않는다
        verify(gateway, times(0)).cancel(any());
    }

    /** 보상 경로는 손상된 포인트 행을 하나도 바꾸지 않고, 다른 회원에게도 영향을 주지 않는다. */
    private void assertPointRowsUntouched() {
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(injected.get());
        PointInvariants.check(jdbcTemplate, OTHER_MEMBER_ID);
    }

    private void assertWarnedOnce(CapturedOutput output, String reason) {
        long reservationId = jdbcTemplate.queryForObject("SELECT id FROM point_reservation", Long.class);
        assertThat(output.getAll().lines().filter(line -> line.contains("보상 취소를 시작합니다")))
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("WARN", "카드 승인 후 포인트 확정 불가, 보상 취소를 시작합니다: paymentId=" + paymentId()
                                + ", legId=" + legId("POINT") + ", reservationId=" + reservationId
                                + ", reason=" + reason)
                        .doesNotContain("20000", "20,000", "80000", "19999"));
    }

    @Test
    void consistentlyReleasedReservationStartsCompensation(CapturedOutput output) throws Exception {
        prepareOrder("P-6");
        corruptBeforeApply(this::releaseConsistently);

        requestPay("P-6").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("RECOVERING"));

        assertCompensationStarted();
        assertPointRowsUntouched();
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
        assertWarnedOnce(output, "NOT_HELD");

        // 비최종이라 재요청은 202이고, 취소할 수 없다
        requestPay("P-6").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("RECOVERING"));
        mockMvc.perform(post("/v1/payments/{id}/cancel", paymentId()).with(TestCallers.as(TestCallers.MEMBER))
                .header("Idempotency-Key", "C-P-6"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_CANCELABLE"));
        // 주문의 활성 결제로 남아 새 키로도 결제할 수 없다
        requestPay("P-6", "K2-P-6")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_ALREADY_HAS_ACTIVE_PAYMENT"));
        verify(gateway, times(1)).authorize(any());
        assertCompensationStarted();
    }

    @Test
    void warnIsLoggedOnlyWhenCompensationCommits(CapturedOutput output) throws Exception {
        prepareOrder("P-6W");
        corruptBeforeApply(this::corruptReservationAmount);
        // 반영 트랜잭션의 작업 잠금은 승인 반영 전후로 두 번이다. 보상을 시작한 뒤인 두 번째에서 실패시켜 전체를 롤백한다
        var delegate = mockingDetails(tasks).getMockCreationSettings().getDefaultAnswer();
        AtomicInteger locks = new AtomicInteger();
        doAnswer(invocation -> {
            if (locks.incrementAndGet() == 2) {
                throw new TransientDataAccessResourceException("작업 완료 중 일시 오류");
            }
            return delegate.answer(invocation);
        }).when(tasks).findForUpdateById(anyLong());

        requestPay("P-6W").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PROCESSING"));

        assertThat(locks).hasValue(2);
        assertThat(count("SELECT COUNT(*) FROM payment_attempt WHERE operation = 'CANCEL'")).isZero();
        assertThat(output.getAll()).doesNotContain("보상 취소를 시작합니다");

        // 조회 복구가 같은 결제의 보상을 커밋하면 그때 한 번만 남는다
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask claimed = claimer.claimNext("compensation-worker").orElseThrow();
        assertThat(recoveryApplier.apply(claimed, gateway.inquire(claimed.authorizationInquiry()))).isEmpty();

        assertCompensationStarted();
        assertWarnedOnce(output, "AMOUNT_MISMATCH");
    }

    /** 해제하지 못한 예약의 WARN도 카드 실패 반영이 커밋될 때만 남긴다. */
    @Test
    void releaseSkippedWarnIsLoggedOnlyWhenFailureCommits(CapturedOutput output) throws Exception {
        prepareOrder("P-6L");
        // 결제사는 거절을 돌려주고, 반영 직전에 예약이 손상된다
        doAnswer(invocation -> {
            corrupt(this::corruptReservationAmount);
            return new GatewayResult.Declined("test");
        }).when(gateway).authorize(any());
        var delegate = mockingDetails(tasks).getMockCreationSettings().getDefaultAnswer();
        AtomicInteger locks = new AtomicInteger();
        doAnswer(invocation -> {
            if (locks.incrementAndGet() == 2) {
                throw new TransientDataAccessResourceException("작업 완료 중 일시 오류");
            }
            return delegate.answer(invocation);
        }).when(tasks).findForUpdateById(anyLong());

        requestPay("P-6L").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PROCESSING"));

        assertThat(locks).hasValue(2);
        assertThat(output.getAll()).doesNotContain("이상 예약으로 남깁니다");

        // 같은 거절을 다시 반영해 커밋하면 그때 한 번만 남는다
        long attemptId = jdbcTemplate.queryForObject("SELECT id FROM payment_attempt", Long.class);
        completion.applyResult(attemptId, new GatewayResult.Declined("test"));

        assertThat(paymentStatus(paymentId())).isEqualTo("FAILED");
        assertThat(output.getAll().lines().filter(line -> line.contains("이상 예약으로 남깁니다")))
                .singleElement()
                .satisfies(line -> assertThat(line).contains("WARN", "paymentId=" + paymentId()
                        + ", legId=" + legId("POINT") + ", reason=AMOUNT_MISMATCH"));
    }

    @Test
    void compensationPolicyIsRegisteredWithConfiguredDefault() {
        assertThat(compensationPolicy.maxAttempts()).isEqualTo(3);
    }

    @Test
    void reservationAmountMismatchCommitsCardRecordAndCompensation(CapturedOutput output) throws Exception {
        prepareOrder("P-6a");
        corruptBeforeApply(this::corruptReservationAmount);

        requestPay("P-6a").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("RECOVERING"));

        assertCompensationStarted();
        assertPointRowsUntouched();
        assertWarnedOnce(output, "AMOUNT_MISMATCH");
    }

    @Test
    void allocationMismatchCommitsCardRecordAndCompensation(CapturedOutput output) throws Exception {
        prepareOrder("P-6b");
        corruptBeforeApply(this::corruptAllocationAmount);

        requestPay("P-6b").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("RECOVERING"));

        assertCompensationStarted();
        assertPointRowsUntouched();
        assertWarnedOnce(output, "ALLOCATION_MISMATCH");
    }

    @Test
    void inquiryApprovedWithCorruptedReservationStartsCompensation() throws Exception {
        prepareOrder("P-6R");
        doAnswer(invocation -> {
            // 결제사는 승인하지만 앱은 응답을 받지 못한다
            invocation.callRealMethod();
            return new GatewayResult.Unknown("test");
        }).when(gateway).authorize(any());
        requestPay("P-6R").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("UNKNOWN"));

        // 작업자를 돌리면 방금 예약한 보상 작업까지 선점하므로, 조회 작업 하나만 직접 선점해 반영한다
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask claimed = claimer.claimNext("compensation-worker").orElseThrow();
        InquiryResult inquiry = gateway.inquire(claimed.authorizationInquiry());
        assertThat(inquiry).isInstanceOf(InquiryResult.Approved.class);
        corrupt(this::corruptReservationAmount);

        assertThat(recoveryApplier.apply(claimed, inquiry)).isEmpty();

        assertCompensationStarted();
        assertPointRowsUntouched();
    }
}
