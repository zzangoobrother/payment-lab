package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.order.OrderStub;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.FakeOrderService;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 커밋 뒤 주문 서비스에 한 번 보내는 비교용 직접 전송(Phase 6c 설계 6.2). */
@AutoConfigureMockMvc
class DirectDeliveryTest extends PartialCancelScenarios {

    private static final String TOKEN = "test-event-token";
    private static final FakeOrderService ORDER_SERVICE = new FakeOrderService();

    @DynamicPropertySource
    static void orderService(DynamicPropertyRegistry registry) {
        registry.add("payment.outbox.order-service-url", ORDER_SERVICE::url);
        registry.add("payment.outbox.order-service-token", () -> TOKEN);
    }

    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;

    private final Map<String, String> registrationIds = new HashMap<>();

    @BeforeEach
    void resetOrderService() {
        ORDER_SERVICE.reset();
    }

    @Override
    protected OrderStub newOrder(String orderRef, long coupon, QuoteItem... items) {
        OrderStub order = super.newOrder(orderRef, coupon, items);
        registrationIds.put(orderRef, testOrders.register(order));
        return order;
    }

    private List<JsonNode> events() {
        return ORDER_SERVICE.received().stream().map(request -> jsonMapper.readTree(request.body())).toList();
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private CancelOutcome cancel(String key, long paymentId, String itemRef) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId, List.of(itemRef)));
    }

    @Test
    void sendsPaidAndEachCancelOnceWithContinuingSequence() {
        // 받는 시점에 다른 커넥션에서 결제 상태가 보이면 커밋 뒤에 보낸 것이다
        List<String> seenByReceiver = new ArrayList<>();
        ORDER_SERVICE.onRequest(request -> seenByReceiver.add(jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', (SELECT COUNT(*) FROM payment_cancel WHERE status = 'COMPLETED'))"
                        + " FROM payment", String.class)));
        long paymentId = paidItems("O-9001", 0, 30_000, item("A", 30_000, 0), item("B", 30_000, 0),
                item("C", 30_000, 0));

        assertThat(cancel("c-1", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);
        doReturn(new CancelResult.Rejected("rejected", Money.won(20_000))).when(gateway).cancel(any());
        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.REJECTED);
        reset(gateway);
        assertThat(cancel("c-3", paymentId, "B").kind()).isEqualTo(CancelResultKind.CANCELED);

        List<JsonNode> events = events();
        assertThat(events).extracting(event -> event.path("type").asString())
                .containsExactly("PAYMENT_PAID", "PAYMENT_CANCELED", "PAYMENT_CANCELED");
        assertThat(events).extracting(event -> event.path("sequence").asLong()).containsExactly(1L, 2L, 3L);
        assertThat(events).extracting(event -> event.path("eventId").asString())
                .doesNotHaveDuplicates()
                .allMatch(eventId -> eventId.matches("[A-Za-z0-9_-]{1,64}"));
        assertThat(events).allSatisfy(event -> {
            assertThat(event.path("paymentId").asLong()).isEqualTo(paymentId);
            assertThat(event.path("channel").asString()).isEqualTo("ONLINE");
            assertThat(event.path("orderRef").asString()).isEqualTo("O-9001");
            assertThat(event.path("registrationId").asString()).isEqualTo(registrationIds.get("O-9001"));
            assertThat(event.path("amount").asLong()).isEqualTo(90_000);
        });
        assertThat(events.get(0).has("cancel")).isFalse();
        assertThat(events.subList(1, 3)).extracting(event -> event.path("cancel").path("canceledTotal").asLong())
                .containsExactly(30_000L, 60_000L);
        assertThat(texts(events.get(1).path("cancel").path("itemRefs"))).containsExactly("A");
        assertThat(texts(events.get(2).path("cancel").path("itemRefs"))).containsExactly("B");
        JsonNode last = events.get(2).path("cancel");
        assertThat(last.path("cardAmount").asLong() + last.path("pointAmount").asLong()).isEqualTo(30_000);
        assertThat(seenByReceiver).containsExactly("PAID:0", "PAID:1", "PAID:2");
    }

    @Test
    void pointOnlyPaymentAndCancelAreSent() {
        // 확정본 줄은 itemRef 순으로 저장되므로 이벤트의 품목도 그 순서다
        long paymentId = paidItems("O-9002", 0, 20_000, item("B", 10_000, 0), item("A", 10_000, 0));

        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "c-1", paymentId, null));

        List<JsonNode> events = events();
        assertThat(events).extracting(event -> event.path("type").asString())
                .containsExactly("PAYMENT_PAID", "PAYMENT_CANCELED");
        assertThat(events).extracting(event -> event.path("sequence").asLong()).containsExactly(1L, 2L);
        JsonNode canceled = events.get(1).path("cancel");
        assertThat(canceled.path("cardAmount").asLong()).isZero();
        assertThat(canceled.path("pointAmount").asLong()).isEqualTo(20_000);
        assertThat(canceled.path("canceledTotal").asLong()).isEqualTo(20_000);
        assertThat(texts(canceled.path("itemRefs"))).containsExactly("A", "B");
    }

    @Test
    void paymentConfirmedByRecoveryIsSent() {
        testOrders.register(testOrders.create("O-9003", Channel.ONLINE, AMOUNT));
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("응답 유실");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(command("PAY-O-9003", "O-9003", AMOUNT, "mock-approve"))
                .view().paymentId();
        reset(gateway);
        assertThat(paymentStatus(paymentId)).isEqualTo("UNKNOWN");
        assertThat(ORDER_SERVICE.received()).isEmpty();

        testTime.advance(Duration.ofSeconds(11));
        worker.runOnce("worker-direct");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(events()).singleElement()
                .satisfies(event -> assertThat(event.path("type").asString()).isEqualTo("PAYMENT_PAID"));
    }

    @Test
    void unregisteredOrderSendsNothing() {
        testOrders.createWithItems("O-9004", Channel.ONLINE, 0, item("A", 10_000, 0), item("B", 10_000, 0));
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-O-9004", "O-9004",
                Channel.ONLINE, List.of(new LegSpec(PaymentMethod.CARD, Money.won(20_000))), "mock-approve"))
                .view().paymentId();

        assertThat(cancel("c-1", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(ORDER_SERVICE.received()).isEmpty();
    }

    @Test
    void failedDeliveryIsNotRetriedAndPaymentStillSucceeds() throws Exception {
        testOrders.register(testOrders.create("O-9005", Channel.ONLINE, AMOUNT));
        ORDER_SERVICE.respondWith(500);

        int status = mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                        .header("Idempotency-Key", "k-9005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderRef\":\"O-9005\",\"channel\":\"ONLINE\","
                                + "\"legs\":[{\"method\":\"CARD\",\"amount\":" + AMOUNT + "}],"
                                + "\"authToken\":\"mock-approve\"}"))
                .andReturn().getResponse().getStatus();

        assertThat(status).isEqualTo(201);
        assertThat(ORDER_SERVICE.received()).hasSize(1);
    }
}
