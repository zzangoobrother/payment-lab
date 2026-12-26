package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.payment.application.AttemptMeters;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelCompletion;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.application.PreparedCancel;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.TestCallers;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 시도 결과·복구 소요·채널별 호출 지연 지표(설계 5.2~5.4).
 * 레지스트리는 컨텍스트가 공유하므로 모두 실행 전후의 증가분으로 단언한다.
 * 결과 키는 {@code 결제사/채널/operation/phase/result/reason}이다.
 */
@ExtendWith(OutputCaptureExtension.class)
class AttemptMetricsTest extends CompensationScenarios {

    private static final String RESULTS = "payment.attempt.results";
    private static final String RECOVERY = "payment.recovery.duration";
    private static final String CALL = "payment.attempt.call";

    @Autowired
    private MeterRegistry registry;
    @Autowired
    private PaymentCompletion paymentCompletion;
    @Autowired
    private CancelCompletion cancelCompletion;
    @Autowired
    private CancelPreparation cancelPreparation;
    @Autowired
    private CancelService cancelService;
    @Autowired
    private RecoveryApplier recoveryApplier;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    private AttemptMeters meters;

    private Map<String, Double> results() {
        Map<String, Double> values = new HashMap<>();
        for (Counter counter : registry.find(RESULTS).counters()) {
            var id = counter.getId();
            values.put(String.join("/", id.getTag("provider"), id.getTag("channel"), id.getTag("operation"),
                    id.getTag("phase"), id.getTag("result"), id.getTag("reason")), counter.count());
        }
        return values;
    }

    /** 늘어난 조합만 돌려준다. 여기에 없는 조합은 늘지 않은 것이다. */
    private Map<String, Double> increased(Map<String, Double> before) {
        Map<String, Double> delta = new HashMap<>();
        results().forEach((key, value) -> {
            double difference = value - before.getOrDefault(key, 0.0);
            if (difference != 0) {
                delta.put(key, difference);
            }
        });
        return delta;
    }

    private long calls(String... tags) {
        return MeterProbe.timerCount(registry, CALL, tags);
    }

    private void pay(Caller caller, Channel channel, String orderRef) {
        testOrders.create(orderRef, channel, AMOUNT);
        paymentService.pay(new PayCommand(caller, "PAY-" + orderRef, orderRef, channel,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT))), "mock-approve"));
    }

    private long paymentIdOf(String orderRef) {
        return jdbcTemplate.queryForObject("SELECT id FROM payment WHERE order_ref = ?", Long.class, orderRef);
    }

    private CancelResultKind cancel(long paymentId) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + paymentId, paymentId)).kind();
    }

    private void respondAuthorize(GatewayResult result) {
        doReturn(result).when(gateway).authorize(any());
    }

    @Test
    void initialResultsAreCountedByProviderAndChannel() {
        Map<String, Double> before = results();

        pay(TestCallers.MEMBER, Channel.ONLINE, "M-1a");
        respondAuthorize(new GatewayResult.Declined("TEST"));
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-1d");
        respondAuthorize(new GatewayResult.Unknown("test"));
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-1u");

        assertThat(increased(before)).containsOnly(
                entry("A/ONLINE/AUTHORIZE/INITIAL/APPROVED/NONE", 1.0),
                entry("A/ONLINE/AUTHORIZE/INITIAL/DECLINED/NONE", 1.0),
                entry("A/ONLINE/AUTHORIZE/INITIAL/UNKNOWN/NONE", 1.0));
    }

    @Test
    void failoverCountsBothProviders() {
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            return "A".equals(request.provider())
                    ? new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED)
                    : invocation.callRealMethod();
        }).when(gateway).authorize(any());
        Map<String, Double> before = results();

        pay(TestCallers.MEMBER, Channel.ONLINE, "M-1f");

        assertThat(increased(before)).containsOnly(
                entry("A/ONLINE/AUTHORIZE/INITIAL/NOT_SENT/CONNECT_FAILED", 1.0),
                entry("B/ONLINE/AUTHORIZE/INITIAL/APPROVED/NONE", 1.0));
    }

    @Test
    void lostResponseThenRecoveryIsCountedOnceEach() {
        Map<String, Double> before = results();
        long count = MeterProbe.timerCount(registry, RECOVERY, "provider", "A", "operation", "AUTHORIZE");
        double seconds = MeterProbe.totalSeconds(registry, RECOVERY, "provider", "A", "operation", "AUTHORIZE");
        long paymentId = payWithLostResponse("M-2");
        Instant createdAt = jdbcTemplate.queryForObject("SELECT created_at FROM payment_attempt",
                LocalDateTime.class).toInstant(ZoneOffset.UTC);
        Map<String, Double> unknown = Map.of("A/ONLINE/AUTHORIZE/INITIAL/UNKNOWN/NONE", 1.0);
        assertThat(increased(before)).isEqualTo(unknown);

        stubInquiry(new InquiryResult.Pending());
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(increased(before)).isEqualTo(unknown);
        assertThat(MeterProbe.timerCount(registry, RECOVERY, "provider", "A", "operation", "AUTHORIZE"))
                .isEqualTo(count);

        reset(gateway);
        testTime.advance(Duration.ofMinutes(1));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(increased(before)).containsOnly(
                entry("A/ONLINE/AUTHORIZE/INITIAL/UNKNOWN/NONE", 1.0),
                entry("A/ONLINE/AUTHORIZE/RECOVERY/APPROVED/NONE", 1.0));
        assertThat(MeterProbe.timerCount(registry, RECOVERY, "provider", "A", "operation", "AUTHORIZE"))
                .isEqualTo(count + 1);
        assertThat(MeterProbe.totalSeconds(registry, RECOVERY, "provider", "A", "operation", "AUTHORIZE") - seconds)
                .isEqualTo(Duration.between(createdAt, testTime.now()).toMillis() / 1000.0, within(0.001));
    }

    @Test
    void recoveryDeclinedIsCounted() {
        payWithLostResponse("M-2d");
        stubInquiry(new InquiryResult.Declined("TEST", Money.won(AMOUNT)));
        testTime.advance(Duration.ofSeconds(10));
        Map<String, Double> before = results();

        worker.runOnce(OWNER);

        assertThat(increased(before)).containsOnly(entry("A/ONLINE/AUTHORIZE/RECOVERY/DECLINED/NONE", 1.0));
    }

    @Test
    void recoveryNotSentHasConfirmedReason() {
        Sending sending = prepareSending("M-2n", "mock-approve");
        testTime.advance(Duration.ofMinutes(6));
        Map<String, Double> before = results();

        worker.runOnce(OWNER);

        assertThat(paymentStatus(sending.paymentId())).isEqualTo("FAILED");
        assertThat(increased(before))
                .containsOnly(entry("A/ONLINE/AUTHORIZE/RECOVERY/NOT_SENT/CONFIRMED_NOT_PROCESSED", 1.0));
    }

    /** 취소 한 건이 어떻게 확정되는지. */
    enum CancelFlow {
        CONFIRMED, REJECTED, UNKNOWN_THEN_CONFIRMED, UNKNOWN_THEN_REJECTED, UNKNOWN_THEN_NOT_PROCESSED;

        /** 이 흐름에서 늘어야 하는 {@code phase/result/reason}. */
        List<String> expected() {
            return switch (this) {
                case CONFIRMED -> List.of("INITIAL/APPROVED/NONE");
                case REJECTED -> List.of("INITIAL/DECLINED/NONE");
                case UNKNOWN_THEN_CONFIRMED -> List.of("INITIAL/UNKNOWN/NONE", "RECOVERY/APPROVED/NONE");
                case UNKNOWN_THEN_REJECTED -> List.of("INITIAL/UNKNOWN/NONE", "RECOVERY/DECLINED/NONE");
                case UNKNOWN_THEN_NOT_PROCESSED ->
                        List.of("INITIAL/UNKNOWN/NONE", "RECOVERY/NOT_SENT/CONFIRMED_NOT_PROCESSED");
            };
        }
    }

    /** 첫 취소 응답을 흐름에 맞게 만든다. 금액은 그 취소의 금액이다. */
    private void stubCancel(CancelFlow flow, long amount) {
        switch (flow) {
            case CONFIRMED -> {
            }
            case REJECTED -> doReturn(new CancelResult.Rejected("TEST", Money.won(amount))).when(gateway).cancel(any());
            default -> doReturn(new CancelResult.Unknown("test")).when(gateway).cancel(any());
        }
    }

    /** 미확정 흐름이면 조회로 확정시킨다. */
    private void confirmByInquiry(CancelFlow flow, long amount, String cancelExtTxId) {
        CancellationInquiryResult result = switch (flow) {
            case UNKNOWN_THEN_CONFIRMED -> new CancellationInquiryResult.Canceled(cancelExtTxId, Money.won(amount));
            case UNKNOWN_THEN_REJECTED -> new CancellationInquiryResult.Rejected("TEST", Money.won(amount));
            case UNKNOWN_THEN_NOT_PROCESSED -> new CancellationInquiryResult.NotFoundFinal();
            case CONFIRMED, REJECTED -> null;
        };
        if (result != null) {
            doReturn(result).when(gateway).inquireCancellation(any());
            testTime.advance(Duration.ofSeconds(10));
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @EnumSource(CancelFlow.class)
    void cancelAndCompensationAreSeparated(CancelFlow flow) {
        startCompensation("M-3c");
        Map<String, Double> before = results();
        long durations = MeterProbe.timerCount(registry, RECOVERY, "operation", "COMPENSATION_CANCEL");
        stubCancel(flow, CARD);
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        confirmByInquiry(flow, CARD, "C-compensation");

        assertThat(increased(before)).containsOnlyKeys(flow.expected().stream()
                .map(tail -> "A/ONLINE/COMPENSATION_CANCEL/" + tail).toList())
                .allSatisfy((key, value) -> assertThat(value).isEqualTo(1.0));
        assertThat(MeterProbe.timerCount(registry, RECOVERY, "operation", "COMPENSATION_CANCEL") - durations)
                .isEqualTo(flow.expected().size() - 1);

        reset(gateway);
        // 확정 미처리 흐름이 예약한 다음 보상 시도는 고객 취소의 실행에 섞이지 않게 지운다
        jdbcTemplate.update("DELETE FROM recovery_task WHERE state = 'PENDING'");
        long paymentId = paidPayment("M-3");
        before = results();
        durations = MeterProbe.timerCount(registry, RECOVERY, "operation", "CANCEL");
        stubCancel(flow, AMOUNT);
        cancel(paymentId);
        confirmByInquiry(flow, AMOUNT, "C-customer");

        assertThat(increased(before)).containsOnlyKeys(flow.expected().stream()
                .map(tail -> "A/ONLINE/CANCEL/" + tail).toList())
                .allSatisfy((key, value) -> assertThat(value).isEqualTo(1.0));
        assertThat(MeterProbe.timerCount(registry, RECOVERY, "operation", "CANCEL") - durations)
                .isEqualTo(flow.expected().size() - 1);
    }

    @Test
    void compensationStartCountsAuthorizationAsApproved() {
        Map<String, Double> before = results();

        startCompensation("M-3s");

        assertThat(increased(before)).containsOnly(entry("A/ONLINE/AUTHORIZE/INITIAL/APPROVED/NONE", 1.0));
    }

    @Test
    void amountMismatchIsUnknown() {
        long paymentId = paidPayment("M-3m");
        doReturn(new CancelResult.Canceled("C-wrong", Money.won(79_123))).when(gateway).cancel(any());
        Map<String, Double> before = results();

        cancel(paymentId);

        assertThat(increased(before)).containsOnly(entry("A/ONLINE/CANCEL/INITIAL/UNKNOWN/NONE", 1.0));
    }

    @Test
    void compensationAmountMismatchIsUnknown() {
        startCompensation("M-3cm");
        doReturn(new CancelResult.Canceled("C-wrong", Money.won(79_123))).when(gateway).cancel(any());
        Map<String, Double> before = results();

        worker.runOnce(OWNER);

        assertThat(increased(before))
                .containsOnly(entry("A/ONLINE/COMPENSATION_CANCEL/INITIAL/UNKNOWN/NONE", 1.0));
    }

    @Test
    void rolledBackResultIsNotCounted() {
        TransactionTemplate rollback = new TransactionTemplate(transactionManager);
        rollback.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        // 복구 반영
        Sending recovering = prepareSending("M-4r", "mock-approve");
        GatewayResult.Approved approved = (GatewayResult.Approved) authorizeAtGateway(recovering);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        Map<String, Double> before = results();
        long durations = MeterProbe.timerCount(registry, RECOVERY);
        rollback.executeWithoutResult(status -> {
            recoveryApplier.apply(claimed, new InquiryResult.Approved(approved.extTxId(), Money.won(AMOUNT)));
            status.setRollbackOnly();
        });
        assertThat(paymentStatus(recovering.paymentId())).isEqualTo("PROCESSING");
        assertThat(increased(before)).isEmpty();
        assertThat(MeterProbe.timerCount(registry, RECOVERY)).isEqualTo(durations);

        // 이어진 복구가 실제로 확정하면 RECOVERY만 센다
        testTime.advance(Duration.ofSeconds(31));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(increased(before)).containsOnly(entry("A/ONLINE/AUTHORIZE/RECOVERY/APPROVED/NONE", 1.0));
        assertThat(MeterProbe.timerCount(registry, RECOVERY)).isEqualTo(durations + 1);

        // 승인 TX2
        Sending sending = prepareSending("M-4a", "mock-approve");
        Map<String, Double> beforeApply = results();
        rollback.executeWithoutResult(status -> {
            paymentCompletion.applyResult(sending.attemptId(), new GatewayResult.Approved("A-rollback"));
            status.setRollbackOnly();
        });
        assertThat(paymentStatus(sending.paymentId())).isEqualTo("PROCESSING");
        assertThat(increased(beforeApply)).isEmpty();

        // 취소 TX2
        long paymentId = paidPayment("M-4c");
        PreparedCancel prepared = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER, "C-M-4c",
                paymentId));
        Map<String, Double> beforeCancel = results();
        rollback.executeWithoutResult(status -> {
            cancelCompletion.applyResult(prepared.cancelAttemptId(),
                    new CancelResult.Canceled("C-rollback", Money.won(AMOUNT)));
            status.setRollbackOnly();
        });
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(increased(beforeCancel)).isEmpty();
    }

    @Test
    void discardedResponseAndReplayAreNotCounted() {
        Sending sending = prepareSending("M-5", "mock-approve");
        GatewayResult late = authorizeAtGateway(sending);
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        Map<String, Double> before = results();

        paymentCompletion.applyResult(sending.attemptId(), late);
        paymentService.pay(command("K-M-5", "M-5", AMOUNT, "mock-approve"));

        assertThat(increased(before)).isEmpty();

        assertThat(cancel(sending.paymentId())).isEqualTo(CancelResultKind.CANCELED);
        Map<String, Double> canceled = results();
        assertThat(cancel(sending.paymentId())).isEqualTo(CancelResultKind.CANCELED);
        assertThat(increased(canceled)).isEmpty();
    }

    @Test
    void failingMetersDoNotChangePaymentCancelOrRecovery() {
        IllegalStateException failure = new IllegalStateException("지표 실패");
        doThrow(failure).when(meters).countResult(any(), any(), any(), any(), any(), any());
        doThrow(failure).when(meters).recordRecovery(any(), any(), any());
        doThrow(failure).when(meters).recordCall(any(), any(), any(), any());

        long paymentId = paidPayment("M-6");
        assertThat(cancel(paymentId)).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");

        long lost = payWithLostResponse("M-6r");
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(lost)).isEqualTo("PAID");
        long attemptId = jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", Long.class, lost);
        assertThat(attemptStatus(attemptId)).isEqualTo("SUCCEEDED");
        Map<String, Object> task = taskRow(attemptId);
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        verify(meters, atLeastOnce()).countResult(any(), any(), any(), any(), any(), any());
        verify(meters, atLeastOnce()).recordRecovery(any(), any(), any());
        verify(meters, atLeastOnce()).recordCall(any(), any(), any(), any());
    }

    /**
     * 최초 결과의 차단은 커밋 뒤 콜백 안에서 지켜야 한다. 우회는 결제 서비스가 커밋 뒤의 예외를 받아
     * DB 상태로 답하므로, 다음 결제사를 실제로 불렀는지까지 본다.
     */
    @Test
    void failingResultMeterDoesNotStopFailover() {
        doThrow(new IllegalStateException("지표 실패")).when(meters)
                .countResult(any(), any(), any(), any(), any(), any());
        List<String> called = new ArrayList<>();
        doAnswer(invocation -> {
            AuthorizationRequest request = invocation.getArgument(0);
            called.add(request.provider());
            return "A".equals(request.provider())
                    ? new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED)
                    : invocation.callRealMethod();
        }).when(gateway).authorize(any());

        pay(TestCallers.MEMBER, Channel.ONLINE, "M-6f");

        assertThat(called).containsExactly("A", "B");
        assertThat(paymentStatus(paymentIdOf("M-6f"))).isEqualTo("PAID");
        verify(meters, atLeastOnce()).countResult(any(), any(), any(), any(), any(), any());
    }

    @Test
    void failingResultMeterDoesNotFailCompensationSend(CapturedOutput output) {
        doThrow(new IllegalStateException("지표 실패")).when(meters)
                .countResult(any(), any(), any(), any(), any(), any());
        startCompensation("M-6k");

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        Map<String, Object> task = jdbcTemplate.queryForMap("""
                SELECT state, apply_failure_count, last_failure FROM recovery_task
                WHERE task_type = 'SEND_COMPENSATION_CANCEL'""");
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        // 작업이 이미 DONE이라 기록기는 아무것도 하지 않는다. 예외가 작업자까지 샜는지는 로그로만 보인다
        assertThat(output).doesNotContain("복구 반영 실패");
        verify(meters, atLeastOnce()).countResult(any(), any(), eq(Operation.COMPENSATION_CANCEL), any(), any(),
                any());
    }

    @Test
    void posAndOnlineChannels() {
        for (Channel channel : Channel.values()) {
            Caller caller = channel == Channel.POS ? TestCallers.terminal("T-01") : TestCallers.MEMBER;
            String other = channel == Channel.POS ? "ONLINE" : "POS";
            Map<String, Double> before = results();
            long authorize = calls("provider", "A", "channel", channel.name(), "operation", "AUTHORIZE");
            long canceled = calls("provider", "A", "channel", channel.name(), "operation", "CANCEL");
            long others = calls("channel", other);

            pay(caller, channel, "M-7-" + channel);
            long paymentId = paymentIdOf("M-7-" + channel);
            cancelService.cancel(new CancelCommand(caller, "C-M-7-" + channel, paymentId));

            assertThat(increased(before)).containsOnly(
                    entry("A/" + channel + "/AUTHORIZE/INITIAL/APPROVED/NONE", 1.0),
                    entry("A/" + channel + "/CANCEL/INITIAL/APPROVED/NONE", 1.0));
            assertThat(calls("provider", "A", "channel", channel.name(), "operation", "AUTHORIZE"))
                    .isEqualTo(authorize + 1);
            assertThat(calls("provider", "A", "channel", channel.name(), "operation", "CANCEL"))
                    .isEqualTo(canceled + 1);
            assertThat(calls("channel", other)).isEqualTo(others);
        }
    }

    @Test
    void callTimerSkipsRequestsNotSentByCircuit() {
        long total = calls();

        respondAuthorize(new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN));
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-7o");
        respondAuthorize(new GatewayResult.NotSent(NotSentReason.BULKHEAD_FULL));
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-7b");
        doThrow(new IllegalStateException("test")).when(gateway).authorize(any());
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-7e");

        assertThat(calls()).isEqualTo(total);

        long first = calls("provider", "A", "operation", "AUTHORIZE");
        respondAuthorize(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
        pay(TestCallers.MEMBER, Channel.ONLINE, "M-7f");

        assertThat(calls("provider", "A", "operation", "AUTHORIZE")).isEqualTo(first + 1);

        reset(gateway);
        long paymentId = paidPayment("M-7c");
        long canceled = calls("operation", "CANCEL");
        doThrow(new IllegalStateException("test")).when(gateway).cancel(any());
        cancel(paymentId);

        assertThat(calls("operation", "CANCEL")).isEqualTo(canceled);
    }

    @Test
    void unregisteredProviderNameDoesNotBreakApply() {
        long paymentId = payWithLostResponse("M-6c");
        jdbcTemplate.update("UPDATE payment_attempt SET provider = 'C'");
        stubInquiry(new InquiryResult.Approved("C-ext-1", Money.won(AMOUNT)));
        testTime.advance(Duration.ofSeconds(10));
        Map<String, Double> before = results();

        worker.runOnce(OWNER);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(increased(before)).containsOnly(entry("C/ONLINE/AUTHORIZE/RECOVERY/APPROVED/NONE", 1.0));
    }
}
