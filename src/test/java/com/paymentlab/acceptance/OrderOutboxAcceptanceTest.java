package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.application.OutboxSender.RunResult;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.OrderServiceContainer;
import com.paymentlab.support.OrderServiceRelay;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 주문 서비스와 결제 앱을 이어 두 앱의 약속(JSON, 인증, 순번, 금액 규칙)을 확인한다(Phase 6c 설계 5, 6.1).
 * 주문과 결제, 취소는 HTTP로 하고, 전송은 배경 스레드를 끄고 {@link OutboxSender#runOnce}를 직접 부른다.
 * 결제 앱은 테스트 시계, 주문 서비스는 실제 시계라서 두 시각은 비교하지 않는다. O 번호는 설계 6.1의 검증 표다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// 컨테이너의 첫 응답이 느려도 흔들리지 않게 읽기 제한을 늘린다. 선점 기한은 묶음의 최대 전송 시간보다 길어야 한다
@TestPropertySource(properties = {"payment.outbox.order-service-token=" + OrderServiceContainer.EVENT_TOKEN,
        "payment.outbox.sender-enabled=false", "payment.outbox.read-timeout=10s",
        "payment.outbox.lease=" + OrderOutboxAcceptanceTest.LEASE_MINUTES + "m"})
class OrderOutboxAcceptanceTest extends IntegrationTest {

    private static final long MEMBER_ID = 1L;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final int LEASE_MINUTES = 5;
    private static final OrderServiceRelay RELAY = new OrderServiceRelay();

    /** 설계 5.2의 예시. 85,000원이고 B의 몫은 34,000원이다. */
    private static final List<Item> EXAMPLE = List.of(new Item("A", 60_000, 6_000), new Item("B", 40_000, 4_000));

    private static OrderServiceContainer orderService;
    /** 한 번 뜨지 못했으면 남은 테스트가 기동 제한 시간을 되풀이해 기다리지 않게 한다. */
    private static boolean startFailed;
    private static SingleConnectionDataSource orderDataSource;

    private record Item(String itemRef, long listAmount, long productDiscount) {
    }

    private record Reply(int status, JsonNode body) {
    }

    @DynamicPropertySource
    static void relayUrl(DynamicPropertyRegistry registry) {
        registry.add("payment.outbox.order-service-url", RELAY::url);
    }

    @AfterAll
    static void stopOrderService() {
        stopContainer();
        if (orderDataSource != null) {
            orderDataSource.destroy();
            orderDataSource = null;
        }
        RELAY.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    OutboxSender sender;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private JdbcTemplate orderDb;

    @BeforeEach
    void startOrderService() throws SQLException {
        RELAY.reset();
        if (orderService == null) {
            startContainer();
        }
        // 컨테이너가 처음 뜰 때 Flyway가 order_lab과 표를 만든다
        if (orderDataSource == null) {
            orderDataSource = new SingleConnectionDataSource(
                    IntegrationTest.mockDbConnection(OrderServiceContainer.DATABASE), true);
        }
        orderDb = new JdbcTemplate(orderDataSource);
        for (String table : List.of("inbox_event", "order_item", "orders")) {
            orderDb.execute("DELETE FROM " + table);
        }
    }

    private void startContainer() {
        assertThat(startFailed).as("앞 테스트에서 주문 서비스가 뜨지 못했습니다").isFalse();
        OrderServiceContainer container = OrderServiceContainer.create(port);
        try {
            container.start();
        } catch (RuntimeException e) {
            startFailed = true;
            container.stop();
            throw e;
        }
        orderService = container;
        RELAY.target(container.url());
    }

    private static void stopContainer() {
        RELAY.target(null);
        if (orderService != null) {
            orderService.stop();
            orderService = null;
        }
    }

    // ---- HTTP

    private Reply send(HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = client.send(request.timeout(TIMEOUT).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(),
                response.body().isEmpty() ? null : json.readTree(response.body()));
    }

    private HttpRequest.Builder orderRequest(String orderRef) {
        return HttpRequest.newBuilder(URI.create(orderService.url() + "/v1/orders/ONLINE/" + orderRef))
                .header("X-Client-Token", OrderServiceContainer.CLIENT_TOKEN);
    }

    private static long amountOf(long coupon, List<Item> items) {
        return items.stream().mapToLong(item -> item.listAmount() - item.productDiscount()).sum() - coupon;
    }

    /** 주문 API로 만든다. 등록 결과를 모르는 503이면 설계대로 같은 요청을 다시 보낸다. */
    private Reply placeOrder(String orderRef, long coupon, List<Item> items) throws Exception {
        String body = json.writeValueAsString(Map.of("memberId", MEMBER_ID, "amount", amountOf(coupon, items),
                "couponDiscount", coupon, "items", items));
        Reply reply = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            reply = send(orderRequest(orderRef).header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)));
            if (reply.status() != 503) {
                break;
            }
        }
        return reply;
    }

    private void placed(String orderRef, long coupon, List<Item> items) throws Exception {
        Reply reply = placeOrder(orderRef, coupon, items);
        assertThat(reply.status()).as("%s", reply.body()).isIn(200, 201);
        assertThat(reply.body().get("registered").booleanValue()).isTrue();
    }

    private JsonNode order(String orderRef) throws Exception {
        Reply reply = send(orderRequest(orderRef).GET());
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(200);
        return reply.body();
    }

    private HttpRequest.Builder paymentRequest(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Idempotency-Key", UUID.randomUUID().toString());
    }

    /** point만큼 적립해 쓰고 나머지는 카드로 결제한다. */
    private Reply pay(String orderRef, long amount, long point, String authToken) throws Exception {
        List<Map<String, Object>> legs = new ArrayList<>();
        legs.add(Map.of("method", "CARD", "amount", amount - point));
        if (point > 0) {
            testPoints.earn(MEMBER_ID, point, testTime.now().plus(Duration.ofDays(30)));
            legs.add(Map.of("method", "POINT", "amount", point));
        }
        String body = json.writeValueAsString(Map.of("orderRef", orderRef, "channel", Channel.ONLINE.name(),
                "legs", legs, "authToken", authToken));
        return send(paymentRequest("/v1/payments").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)));
    }

    private long paid(String orderRef, long amount, long point) throws Exception {
        Reply reply = pay(orderRef, amount, point, "mock-approve");
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(201);
        assertThat(reply.body().get("status").stringValue()).isEqualTo("PAID");
        return reply.body().get("paymentId").longValue();
    }

    /** 품목을 주지 않으면 남은 것 전부를 취소한다. */
    private void cancel(long paymentId, String... itemRefs) throws Exception {
        HttpRequest.Builder request = paymentRequest("/v1/payments/" + paymentId + "/cancel");
        if (itemRefs.length == 0) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                    json.writeValueAsString(Map.of("itemRefs", List.of(itemRefs))), StandardCharsets.UTF_8));
        }
        Reply reply = send(request);
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(200);
    }

    // ---- 전송과 확인

    private void drain() {
        for (int i = 0; i < 20; i++) {
            RunResult result = sender.runOnce();
            if (result == RunResult.IDLE) {
                return;
            }
            assertThat(result).isEqualTo(RunResult.MORE);
        }
        throw new AssertionError("20바퀴 안에 끝나지 않았습니다");
    }

    /** 순번 순의 {@code 상태:마지막 결과}. */
    private List<String> events() {
        return jdbcTemplate.queryForList("SELECT CONCAT(state, ':', COALESCE(last_result, '-')) FROM outbox_event"
                + " ORDER BY payment_id, sequence", String.class);
    }

    private long eventId(int sequence) {
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_event WHERE sequence = ?", Long.class, sequence);
    }

    private List<Integer> forwardedStatuses() {
        return RELAY.forwarded().stream().map(OrderServiceRelay.Forwarded::status).toList();
    }

    private Map<String, Object> orderRow(String orderRef) {
        return orderDb.queryForMap("SELECT status, payment_id, canceled_amount, last_sequence, updated_at"
                + " FROM orders WHERE order_ref = ?", orderRef);
    }

    private long inboxCount() {
        return orderDb.queryForObject("SELECT COUNT(*) FROM inbox_event", Long.class);
    }

    private static List<String> itemStates(JsonNode order) {
        List<String> states = new ArrayList<>();
        for (JsonNode item : order.get("items")) {
            states.add(item.get("itemRef").stringValue() + ":" + item.get("canceled").booleanValue());
        }
        return states;
    }

    private static void assertOrder(JsonNode order, String status, long paymentId, long canceledAmount) {
        assertThat(order.get("status").stringValue()).isEqualTo(status);
        assertThat(order.get("paymentId").longValue()).isEqualTo(paymentId);
        assertThat(order.get("canceledAmount").longValue()).isEqualTo(canceledAmount);
    }

    // ---- 시나리오

    /** O-17. */
    @Test
    void orderFollowsPayment() throws Exception {
        Reply created = placeOrder("O-17", 5_000, EXAMPLE);
        assertThat(created.status()).as("%s", created.body()).isIn(200, 201);
        assertThat(order("O-17").get("status").stringValue()).isEqualTo("PAYMENT_PENDING");
        assertThat(order("O-17").get("registered").booleanValue()).isTrue();

        long paymentId = paid("O-17", 85_000, 20_000);
        drain();
        assertOrder(order("O-17"), "PAID", paymentId, 0);
        assertThat(itemStates(order("O-17"))).containsExactly("A:false", "B:false");

        cancel(paymentId, "B");
        drain();
        assertOrder(order("O-17"), "PARTIALLY_CANCELED", paymentId, 34_000);
        assertThat(itemStates(order("O-17"))).containsExactly("A:false", "B:true");

        cancel(paymentId);
        drain();
        assertOrder(order("O-17"), "CANCELED", paymentId, 85_000);
        assertThat(itemStates(order("O-17"))).containsExactly("A:true", "B:true");

        assertThat(events()).containsExactly("SENT:-", "SENT:-", "SENT:-");
        assertThat(forwardedStatuses()).containsExactly(200, 200, 200);
    }

    /** O-6. */
    @Test
    void lostResponseIsAppliedOnce() throws Exception {
        placed("O-6", 5_000, EXAMPLE);
        long paymentId = paid("O-6", 85_000, 20_000);
        drain();
        cancel(paymentId, "B");
        RELAY.dropNextResponse();

        assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);
        assertThat(events()).containsExactly("SENT:-", "PENDING:IO_ERROR");
        Map<String, Object> applied = orderRow("O-6");
        assertThat(applied).containsEntry("status", "PARTIALLY_CANCELED").containsEntry("canceled_amount", 34_000L)
                .containsEntry("last_sequence", 2L);

        testTime.advance(Duration.ofSeconds(1));
        drain();

        assertThat(events()).containsExactly("SENT:-", "SENT:-");
        assertThat(forwardedStatuses()).containsExactly(200, 200, 200);
        assertThat(RELAY.forwarded().get(2).body()).isEqualTo(RELAY.forwarded().get(1).body());
        assertThat(orderRow("O-6")).isEqualTo(applied);
        assertThat(inboxCount()).isEqualTo(2);
    }

    /** O-7. */
    @Test
    void leaseTakenOverIsAppliedOnce() throws Exception {
        placed("O-7", 5_000, EXAMPLE);
        long paymentId = paid("O-7", 85_000, 20_000);
        drain();
        cancel(paymentId, "B");
        OrderServiceRelay.Held held = RELAY.holdNextResponse();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Map<String, Object> sentBySecond;
        try {
            Future<RunResult> first = executor.submit(() -> sender.runOnce());
            assertThat(held.forwarded().await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            testTime.advance(Duration.ofMinutes(LEASE_MINUTES).plusSeconds(1));

            assertThat(sender.runOnce()).isEqualTo(RunResult.MORE);

            sentBySecond = jdbcTemplate.queryForMap("SELECT * FROM outbox_event WHERE sequence = 2");
            assertThat(sentBySecond).containsEntry("state", "SENT").containsEntry("attempt_count", 1);
            held.release().countDown();
            assertThat(first.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(RunResult.MORE);
        } finally {
            held.release().countDown();
            executor.shutdownNow();
        }

        assertThat(jdbcTemplate.queryForMap("SELECT * FROM outbox_event WHERE sequence = 2"))
                .isEqualTo(sentBySecond);
        assertThat(forwardedStatuses()).containsExactly(200, 200, 200);
        assertThat(orderRow("O-7")).containsEntry("canceled_amount", 34_000L).containsEntry("last_sequence", 2L);
        assertThat(inboxCount()).isEqualTo(2);
    }

    /** 첫 결제가 실패하면 이벤트가 없고, 둘째 결제의 완료가 순번 1로 나간다. */
    @Test
    void secondPaymentAfterFailure() throws Exception {
        placed("O-2P", 5_000, EXAMPLE);
        Reply declined = pay("O-2P", 85_000, 0, "mock-decline");
        assertThat(declined.body().get("status").stringValue()).isEqualTo("FAILED");
        assertThat(events()).isEmpty();

        long paymentId = paid("O-2P", 85_000, 0);
        assertThat(paymentId).isNotEqualTo(declined.body().get("paymentId").longValue());
        drain();

        assertOrder(order("O-2P"), "PAID", paymentId, 0);
        assertThat(jdbcTemplate.queryForList("SELECT CONCAT(payment_id, ':', sequence) FROM outbox_event",
                String.class)).containsExactly(paymentId + ":1");
    }

    /** O-10. */
    @Test
    void paymentContinuesWhileOrderServiceIsDown() throws Exception {
        placed("O-10", 5_000, EXAMPLE);
        stopContainer();

        long paymentId = paid("O-10", 85_000, 20_000);
        assertThat(sender.runOnce()).isEqualTo(RunResult.UNAVAILABLE);
        cancel(paymentId, "B");
        assertThat(events()).containsExactly("PENDING:IO_ERROR", "PENDING:-");

        startContainer();
        testTime.advance(Duration.ofSeconds(1));
        drain();

        assertThat(events()).containsExactly("SENT:-", "SENT:-");
        assertOrder(order("O-10"), "PARTIALLY_CANCELED", paymentId, 34_000);
        assertThat(itemStates(order("O-10"))).containsExactly("A:false", "B:true");
    }

    /** O-16a. 주문 DB가 순번 1을 반영하기 전으로 돌아간 상황이다. */
    @Test
    void restoredOrderDatabase() throws Exception {
        placed("O-16", 5_000, EXAMPLE);
        long paymentId = paid("O-16", 85_000, 20_000);
        drain();
        orderDb.update("DELETE FROM inbox_event");
        orderDb.update("UPDATE orders SET status = 'PAYMENT_PENDING', payment_id = NULL, last_sequence = 0"
                + " WHERE order_ref = 'O-16'");
        cancel(paymentId, "B");

        drain();
        assertThat(events()).containsExactly("SENT:-", "PARKED:HTTP_409");
        assertThat(order("O-16").get("status").stringValue()).isEqualTo("PAYMENT_PENDING");

        retry(eventId(1));
        retry(eventId(2));
        drain();

        assertThat(events()).containsExactly("SENT:-", "SENT:-");
        assertThat(forwardedStatuses()).containsExactly(200, 409, 200, 200);
        assertOrder(order("O-16"), "PARTIALLY_CANCELED", paymentId, 34_000);
        assertThat(itemStates(order("O-16"))).containsExactly("A:false", "B:true");
    }

    private void retry(long id) throws Exception {
        Reply reply = send(HttpRequest
                .newBuilder(URI.create("http://localhost:" + port + "/v1/ops/outbox-events/" + id + "/retry"))
                .header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", "tester")
                .POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(200);
    }

    /** O-14. SQL로 넣은 주문과 번호가 겹치면 그 결제는 주문 서비스의 주문과 무관하다. */
    @Test
    void conflictingLegacyOrder() throws Exception {
        testOrders.create("O-14", Channel.ONLINE, 85_000);

        Reply rejected = placeOrder("O-14", 5_000, EXAMPLE);

        assertThat(rejected.status()).as("%s", rejected.body()).isEqualTo(409);
        assertThat(rejected.body().get("code").stringValue()).isEqualTo("REGISTRATION_REJECTED");
        paid("O-14", 85_000, 0);
        drain();
        assertThat(events()).isEmpty();
        assertThat(RELAY.forwarded()).isEmpty();
        assertThat(order("O-14").get("status").stringValue()).isEqualTo("PAYMENT_PENDING");
    }

    /**
     * 품목 번호의 한글, 이모지, 따옴표, 대소문자만 다른 값이 등록(주문 → 결제)과 이벤트(결제 → 주문)를 오가도
     * 바이트까지 같은 품목으로 남는다.
     */
    @Test
    void itemRefsSurviveBothServices() throws Exception {
        List<String> refs = List.of("상품-가", "🎁", "따\"옴'표\\", "Sku", "sku");
        placed("O-REF", 0, refs.stream().map(ref -> new Item(ref, 10_000, 0)).toList());
        List<String> expectedBytes = refs.stream()
                .map(ref -> HexFormat.of().withUpperCase().formatHex(ref.getBytes(StandardCharsets.UTF_8)))
                .toList();
        assertThat(jdbcTemplate.queryForList("SELECT HEX(item_ref) FROM order_item ORDER BY id", String.class))
                .containsExactlyElementsOf(expectedBytes);
        assertThat(orderDb.queryForList("SELECT HEX(item_ref) FROM order_item ORDER BY id", String.class))
                .containsExactlyElementsOf(expectedBytes);

        long paymentId = paid("O-REF", 50_000, 0);
        drain();
        cancel(paymentId, "🎁", "따\"옴'표\\", "sku");
        drain();

        assertOrder(order("O-REF"), "PARTIALLY_CANCELED", paymentId, 30_000);
        assertThat(itemStates(order("O-REF"))).containsExactly("상품-가:false", "🎁:true", "따\"옴'표\\:true",
                "Sku:false", "sku:true");
        assertThat(jdbcTemplate.queryForList("""
                SELECT l.item_ref FROM payment_cancel_item i
                JOIN payment_quote_line l ON l.id = i.completed_line_id""", String.class))
                .containsExactlyInAnyOrder("🎁", "따\"옴'표\\", "sku");

        cancel(paymentId, "상품-가", "Sku");
        drain();

        assertOrder(order("O-REF"), "CANCELED", paymentId, 50_000);
        assertThat(itemStates(order("O-REF"))).allMatch(state -> state.endsWith(":true"));
        assertThat(events()).containsExactly("SENT:-", "SENT:-", "SENT:-");
    }
}
