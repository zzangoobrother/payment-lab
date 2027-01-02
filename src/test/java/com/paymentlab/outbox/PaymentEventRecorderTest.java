package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.paymentlab.order.OrderStub;
import com.paymentlab.outbox.application.PaymentEventRecorder;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 확정과 같은 트랜잭션에 이벤트를 저장한다(Phase 6c 설계 5.5). O 번호는 설계 6.1의 검증 표다. */
class PaymentEventRecorderTest extends PartialCancelScenarios {

    private static final String FAILOVER_POLICY = "test-outbox-failover";

    @DynamicPropertySource
    static void deadProvider(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry, DeadGateway.PROVIDER);
    }

    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    PaymentEventRecorder recorder;
    @MockitoSpyBean
    OutboxStore store;

    private final Map<String, String> registrationIds = new HashMap<>();

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    @Override
    protected OrderStub newOrder(String orderRef, long coupon, QuoteItem... items) {
        OrderStub order = super.newOrder(orderRef, coupon, items);
        registrationIds.put(orderRef, testOrders.register(order));
        return order;
    }

    /** 품목이 없는 등록된 주문. */
    private void registeredOrder(String orderRef, long amount) {
        registrationIds.put(orderRef, testOrders.register(testOrders.create(orderRef, Channel.ONLINE, amount)));
    }

    private long pay(String key, String orderRef, long amount, String token) {
        return paymentService.pay(command(key, orderRef, amount, token)).view().paymentId();
    }

    private CancelOutcome cancel(String key, long paymentId, String... itemRefs) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId,
                itemRefs.length == 0 ? null : List.of(itemRefs)));
    }

    /** 응답을 잃게 하는 취소 장애. 앱의 read timeout(2초)을 넘긴다. */
    private void fault(long paymentId, String action) {
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), action, 3_000);
    }

    private void recover() {
        assertThat(worker.runOnce("worker-outbox")).isEqualTo(1);
    }

    private List<Map<String, Object>> rows(long paymentId) {
        return jdbcTemplate.queryForList("SELECT * FROM outbox_event WHERE payment_id = ? ORDER BY sequence",
                paymentId);
    }

    private long eventCount() {
        return count("SELECT COUNT(*) FROM outbox_event");
    }

    private JsonNode body(Map<String, Object> row) {
        return jsonMapper.readTree((String) row.get("payload"));
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    /** 결제 완료 이벤트 한 행의 열과 본문을 DB의 결제와 맞춰 본다. */
    private void assertPaidOnly(long paymentId, String orderRef, long amount) {
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(rows(paymentId)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("sequence", 1).containsEntry("event_type", "PAYMENT_PAID")
                    .containsEntry("state", "PENDING").containsEntry("attempt_count", 0);
            assertThat(row.get("cancel_id")).isNull();
            assertThat(row.get("lease_owner")).isNull();
            assertThat(row.get("sent_at")).isNull();
            assertThat(row.get("next_attempt_at")).isEqualTo(row.get("created_at"));
            JsonNode body = body(row);
            // DB의 시각은 UTC다. JVM 시간대로 저장하면 어긋난다
            assertThat(row.get("created_at")).isEqualTo(
                    LocalDateTime.ofInstant(Instant.parse(body.path("occurredAt").asString()), ZoneOffset.UTC));
            assertThat(body.path("eventId").asString()).isEqualTo(row.get("event_id"));
            assertThat(body.path("type").asString()).isEqualTo("PAYMENT_PAID");
            assertThat(body.path("sequence").asInt()).isEqualTo(1);
            assertThat(body.path("paymentId").asLong()).isEqualTo(paymentId);
            assertThat(body.path("channel").asString()).isEqualTo("ONLINE");
            assertThat(body.path("orderRef").asString()).isEqualTo(orderRef);
            assertThat(body.path("registrationId").asString()).isEqualTo(registrationIds.get(orderRef));
            assertThat(body.path("amount").asLong()).isEqualTo(amount);
            assertThat(body.has("cancel")).isFalse();
        });
    }

    /** 완료된 취소 건마다 이벤트가 하나이고 몫, 품목, 누적액이 취소 건과 같은지 본다. */
    private void assertCancelEvents(long paymentId) {
        List<Map<String, Object>> cancels = jdbcTemplate.queryForList("SELECT id, card_amount, point_amount"
                + " FROM payment_cancel WHERE payment_id = ? AND status = 'COMPLETED' ORDER BY id", paymentId);
        List<Map<String, Object>> events = rows(paymentId);
        assertThat(events).hasSize(cancels.size() + 1);
        assertThat(events.getFirst()).containsEntry("event_type", "PAYMENT_PAID");
        long canceledTotal = 0;
        for (int i = 0; i < cancels.size(); i++) {
            Map<String, Object> cancel = cancels.get(i);
            Map<String, Object> row = events.get(i + 1);
            long card = ((Number) cancel.get("card_amount")).longValue();
            long point = ((Number) cancel.get("point_amount")).longValue();
            canceledTotal += card + point;
            assertThat(row).containsEntry("sequence", i + 2).containsEntry("event_type", "PAYMENT_CANCELED")
                    .containsEntry("cancel_id", cancel.get("id"));
            JsonNode body = body(row);
            assertThat(body.path("sequence").asInt()).isEqualTo(i + 2);
            JsonNode canceled = body.path("cancel");
            assertThat(canceled.path("cancelId").asLong()).isEqualTo(((Number) cancel.get("id")).longValue());
            assertThat(canceled.path("cardAmount").asLong()).isEqualTo(card);
            assertThat(canceled.path("pointAmount").asLong()).isEqualTo(point);
            assertThat(canceled.path("canceledTotal").asLong()).isEqualTo(canceledTotal);
            assertThat(texts(canceled.path("itemRefs"))).containsExactlyInAnyOrderElementsOf(
                    jdbcTemplate.queryForList("SELECT l.item_ref FROM payment_cancel_item i"
                            + " JOIN payment_quote_line l ON l.id = i.quote_line_id WHERE i.cancel_id = ?",
                            String.class, cancel.get("id")));
        }
    }

    private List<String> itemRefsOf(long paymentId, int sequence) {
        return texts(body(rows(paymentId).get(sequence - 1)).path("cancel").path("itemRefs"));
    }

    /** O-1. */
    @Test
    void paidPaths() {
        registeredOrder("O-9101", AMOUNT);
        long approved = pay("K-9101", "O-9101", AMOUNT, "mock-approve");
        assertPaidOnly(approved, "O-9101", AMOUNT);

        // 첫 후보에 연결하지 못해 B로 우회한 승인
        routePolicies.activate(FAILOVER_POLICY, List.of(Rule.of("*", "*", DeadGateway.PROVIDER, "B")));
        registeredOrder("O-9102", AMOUNT);
        long failedOver = pay("K-9102", "O-9102", AMOUNT, "mock-approve");
        assertThat(count("SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id"
                + " WHERE l.payment_id = ?", failedOver)).isEqualTo(2);
        assertPaidOnly(failedOver, "O-9102", AMOUNT);
        routePolicies.restoreSeed();

        // 응답을 잃고 복구가 확정한 승인
        registeredOrder("O-9103", AMOUNT);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("응답 반영 전 중단 재현");
        }).when(gateway).authorize(any());
        long recovered = pay("K-9103", "O-9103", AMOUNT, "mock-approve");
        reset(gateway);
        assertThat(rows(recovered)).isEmpty();
        testTime.advance(Duration.ofSeconds(11));
        recover();
        assertPaidOnly(recovered, "O-9103", AMOUNT);

        long pointOnly = paidItems("O-9104", 1_000, 19_000, item("A", 10_000, 0), item("B", 10_000, 0));
        assertPaidOnly(pointOnly, "O-9104", 19_000);
    }

    /** O-2: 요청 취소와 복구의 취소. */
    @Test
    void cancelPaths() {
        long paymentId = paidItems("O-9201", 0, 30_000, item("A", 30_000, 0), item("B", 30_000, 0),
                item("C", 30_000, 0));

        assertThat(cancel("c-1", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertCancelEvents(paymentId);

        fault(paymentId, "DELAY_AFTER_SAVE");
        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(rows(paymentId)).hasSize(2);
        testTime.advance(Duration.ofSeconds(11));
        recover();
        assertCancelEvents(paymentId);
        assertThat(itemRefsOf(paymentId, 2)).containsExactly("A");
        assertThat(itemRefsOf(paymentId, 3)).containsExactly("B");

        assertThat(cancel("c-3", paymentId, "C").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertCancelEvents(paymentId);
        assertThat(body(rows(paymentId).getLast()).path("cancel").path("canceledTotal").asLong())
                .isEqualTo(90_000);
    }

    /** O-2: 카드 몫이 0원인 취소. */
    @Test
    void cancelPathsWithoutCardShare() {
        // 포인트 1점은 바이트 순으로 앞선 P가 받으므로 P의 취소는 결제사를 부르지 않는다
        long paymentId = paidItems("O-9202", 0, 1, item("P", 1, 0), item("Q", 1, 0));

        assertThat(cancel("c-1", paymentId, "P").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertCancelEvents(paymentId);
        assertThat(itemRefsOf(paymentId, 2)).containsExactly("P");
    }

    /** O-2: 품목 없는 전액 취소. */
    @Test
    void cancelPathsWithoutItems() {
        registeredOrder("O-9203", AMOUNT);
        long paymentId = pay("K-9203", "O-9203", AMOUNT, "mock-approve");

        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        assertCancelEvents(paymentId);
        assertThat(itemRefsOf(paymentId, 2)).isEmpty();
        assertThat(body(rows(paymentId).getLast()).path("cancel").path("canceledTotal").asLong())
                .isEqualTo(AMOUNT);
    }

    /** O-2: 마지막 취소에는 0원 품목도 들어간다. */
    @Test
    void lastCancelPathIncludesFreeItem() {
        long paymentId = paidItems("O-9204", 0, 0, item("A", 10_000, 0), item("GIFT", 1_000, 1_000));

        assertThat(cancel("c-1", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertCancelEvents(paymentId);
        assertThat(itemRefsOf(paymentId, 2)).containsExactlyInAnyOrder("A", "GIFT");
    }

    /** 품목 번호의 한글, 이모지, 따옴표, 대소문자는 본문에 그대로 남는다. */
    @Test
    void itemRefsAreKeptExactly() {
        String korean = "한글 \"품목\" '😀'";
        long paymentId = paidItems("O-9205", 0, 0, item("a", 10_000, 0), item("A", 20_000, 0),
                item(korean, 30_000, 0));

        cancel("c-1", paymentId, "a");
        cancel("c-2", paymentId, korean);

        assertThat(itemRefsOf(paymentId, 2)).containsExactly("a");
        assertThat(itemRefsOf(paymentId, 3)).containsExactly(korean);
        assertCancelEvents(paymentId);
    }

    /** O-3: 결제 실패와 보상 취소. */
    @Test
    void noEventForFailedOrCompensatedPayment() {
        registeredOrder("O-9301", AMOUNT);
        long declined = pay("K-9301", "O-9301", AMOUNT, "mock-decline");
        assertThat(paymentStatus(declined)).isEqualTo("FAILED");

        testPoints.earn(MEMBER_ID, 20_000, testTime.now().plus(Duration.ofDays(30)));
        registeredOrder("O-9302", 100_000);
        long compensated = compensateExistingOrder("O-9302");
        assertThat(count("SELECT COUNT(*) FROM payment WHERE id = ? AND order_registration_id IS NOT NULL",
                compensated)).isEqualTo(1);

        assertThat(eventCount()).isZero();
    }

    /** O-3: 거절되거나 미처리로 닫힌 취소. */
    @Test
    void noEventForRejectedOrNotProcessedCancel() {
        long paymentId = paidExample("O-9303");
        fault(paymentId, "REJECT");
        assertThat(cancel("c-1", paymentId, "B").kind()).isEqualTo(CancelResultKind.REJECTED);

        fault(paymentId, "DROP_BEFORE_SAVE");
        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        testTime.advance(Duration.ofMinutes(6));
        recover();

        assertThat(cancelStates(paymentId)).containsExactly("REJECTED:26000:8000", "NOT_PROCESSED:26000:8000");
        assertThat(rows(paymentId)).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("event_type", "PAYMENT_PAID"));
    }

    /** O-3: 등록되지 않은 주문의 승인과 취소. */
    @Test
    void noEventForUnregisteredOrder() {
        testOrders.create("O-9304", Channel.ONLINE, AMOUNT);
        long paymentId = pay("K-9304", "O-9304", AMOUNT, "mock-approve");

        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(eventCount()).isZero();
    }

    /** O-3: V16 전에 시작한 결제는 적용 뒤에 승인이 확정되거나 취소돼도 이벤트가 없다. */
    @Test
    void noEventForPaymentStartedBeforeMigration() {
        registeredOrder("O-9305", AMOUNT);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("응답 반영 전 중단 재현");
        }).when(gateway).authorize(any());
        long paymentId = pay("K-9305", "O-9305", AMOUNT, "mock-approve");
        reset(gateway);
        jdbcTemplate.update("UPDATE payment SET order_registration_id = NULL WHERE id = ?", paymentId);

        testTime.advance(Duration.ofSeconds(11));
        recover();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(eventCount()).isZero();
    }

    /** 행을 넣은 뒤에 실패시켜, 넣은 행까지 확정과 함께 롤백되는지 본다. */
    private void breakStore() {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("이벤트 저장 실패 재현");
        }).when(store).insert(any());
    }

    /** O-4: 결제사를 부른 승인과 취소. */
    @Test
    void insertFailureRollsBackAndRecoveryConfirms() {
        registeredOrder("O-9401", AMOUNT);
        breakStore();
        long paymentId = pay("K-9401", "O-9401", AMOUNT, "mock-approve");

        assertThat(paymentStatus(paymentId)).isEqualTo("PROCESSING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(eventCount()).isZero();

        reset(store);
        testTime.advance(Duration.ofSeconds(11));
        recover();
        assertPaidOnly(paymentId, "O-9401", AMOUNT);

        breakStore();
        assertThat(cancel("c-1", paymentId).kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'")).isZero();
        assertThat(rows(paymentId)).hasSize(1);

        reset(store);
        testTime.advance(Duration.ofSeconds(11));
        recover();
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertCancelEvents(paymentId);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    /** O-4: 결제사를 부르지 않는 포인트 단독 결제. */
    @Test
    void insertFailureRollsBackPointOnlyPayment() {
        newOrder("O-9402", 0, item("A", 10_000, 0));
        testPoints.earn(MEMBER_ID, 10_000, testTime.now().plus(Duration.ofDays(30)));
        PayCommand command = new PayCommand(TestCallers.MEMBER, "K-9402", "O-9402", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(10_000))), null);
        breakStore();

        assertThatThrownBy(() -> paymentService.pay(command)).hasMessageContaining("이벤트 저장 실패 재현");

        assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
        assertThat(count("SELECT COUNT(*) FROM idempotency_request")).isZero();
        assertThat(eventCount()).isZero();
        assertThat(pointBalance()).isEqualTo(10_000);

        reset(store);
        long paymentId = paymentService.pay(command).view().paymentId();
        assertPaidOnly(paymentId, "O-9402", 10_000);
        assertThat(eventCount()).isEqualTo(1);
    }

    /** O-4: 결제사를 부르지 않는 카드 몫 0원 취소. */
    @Test
    void insertFailureRollsBackCancelWithoutCardShare() {
        long paymentId = paidItems("O-9403", 0, 1, item("P", 1, 0), item("Q", 1, 0));
        breakStore();

        assertThatThrownBy(() -> cancel("c-1", paymentId, "P")).hasMessageContaining("이벤트 저장 실패 재현");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_cancel")).isZero();
        assertThat(cancelIdempotencyRows()).isZero();
        assertThat(restoreCount()).isZero();
        assertThat(rows(paymentId)).hasSize(1);

        reset(store);
        assertThat(cancel("c-1", paymentId, "P").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertCancelEvents(paymentId);
    }

    /** 결제 완료 이벤트가 없으면 취소의 순번이 1이 되어 CHECK에 걸리고 확정이 롤백된다. */
    @Test
    void cancelWithoutPaidEventFails() {
        long paymentId = paidItems("O-9404", 0, 1, item("P", 1, 0), item("Q", 1, 0));
        jdbcTemplate.update("DELETE FROM outbox_event WHERE payment_id = ?", paymentId);

        assertThatThrownBy(() -> cancel("c-1", paymentId, "P"))
                .hasStackTraceContaining("chk_outbox_event_sequence");
        // 결제사를 부른 취소는 TX2가 롤백되어 진행 중으로 남는다
        assertThat(cancel("c-2", paymentId, "Q").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(cancelStates(paymentId)).containsExactly("IN_PROGRESS:1:0");
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'")).isZero();
        assertThat(eventCount()).isZero();
    }

    @Test
    void secondPaymentAfterFailure() {
        registeredOrder("O-9405", AMOUNT);
        long failed = pay("K-9405-1", "O-9405", AMOUNT, "mock-decline");
        long paid = pay("K-9405-2", "O-9405", AMOUNT, "mock-approve");

        assertThat(paid).isNotEqualTo(failed);
        assertPaidOnly(paid, "O-9405", AMOUNT);
        assertThat(eventCount()).isEqualTo(1);
    }

    @Test
    void outsideTransaction() {
        Money amount = Money.won(AMOUNT);
        Payment payment = Payment.start("O-9406", Channel.ONLINE, MEMBER_ID, amount,
                List.of(new LegSpec(PaymentMethod.CARD, amount)), "ANY", "registration", testTime.now());
        PaymentCancel cancel = PaymentCancel.start(1L, amount, Money.ZERO, 1L, testTime.now());

        assertThat(payment.status()).isEqualTo(PaymentStatus.PROCESSING);
        assertThatThrownBy(() -> recorder.paid(payment, testTime.now()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> recorder.canceled(payment, cancel, amount, testTime.now()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }
}
