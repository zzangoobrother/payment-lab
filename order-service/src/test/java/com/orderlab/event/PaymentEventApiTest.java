package com.orderlab.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.orderlab.support.OrderIntegrationTest;
import com.orderlab.web.TokenInterceptor;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class PaymentEventApiTest extends OrderIntegrationTest {

    @Test
    void appliesPaidAndCancels() throws Exception {
        putOrder("O-1", SAMPLE);

        assertApplied(send(paid("E-1", "O-1", 10)));
        assertOrder("O-1", "PAID", 0, 1);
        assertApplied(send(cancel("E-2", "O-1", 10, 2, 26_000, 8_000, 34_000, "\"B\"")));
        assertOrder("O-1", "PARTIALLY_CANCELED", 34_000, 2);
        assertThat(canceledItems("O-1")).containsExactly("B");
        assertApplied(send(cancel("E-3", "O-1", 10, 3, 51_000, 0, 85_000, "\"A\"")));

        assertOrder("O-1", "CANCELED", 85_000, 3);
        assertThat(canceledItems("O-1")).containsExactly("A", "B");
        assertThat(getOrder("O-1").body().path("paymentId").asLong()).isEqualTo(10);
        assertThat(countInbox()).isEqualTo(3);
    }

    @Test
    void recordsReceivedAtWithServiceClock() throws Exception {
        putOrder("O-1", SAMPLE);
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);

        assertApplied(send(paid("E-1", "O-1", 10)));

        // 본문의 occurredAt은 과거 값이다
        assertThat(jdbc.queryForObject("SELECT received_at FROM inbox_event", LocalDateTime.class))
                .isBetween(before, LocalDateTime.now(ZoneOffset.UTC).plusSeconds(1));
    }

    /** O-11 */
    @Test
    void duplicateIsAppliedOnce() throws Exception {
        putOrder("O-1", SAMPLE);
        String event = paid("E-1", "O-1", 10);
        List<Callable<Response>> requests = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            requests.add(() -> send(event));
        }

        List<Response> responses = concurrently(requests);

        assertThat(responses).hasSize(20).allSatisfy(PaymentEventApiTest::assertApplied);
        assertThat(countInbox()).isEqualTo(1);
        assertOrder("O-1", "PAID", 0, 1);
    }

    @Test
    void sameIdDifferentBody() throws Exception {
        putOrder("O-1", SAMPLE);
        String event = paid("E-1", "O-1", 10);
        send(event);
        var stored = row("O-1");

        assertRejected(send(event + " "), 422, "EVENT_REJECTED");
        assertRejected(send(event.replace("\"sequence\":1", "\"sequence\": 1")), 422, "EVENT_REJECTED");

        assertThat(row("O-1")).isEqualTo(stored);
        assertThat(countInbox()).isEqualTo(1);
        assertApplied(send(event));
    }

    @Test
    void sameIdOrPaymentOnOtherOrder() throws Exception {
        // 겹치는 시점은 실행마다 달라 여러 번 돌린다
        for (int round = 0; round < 5; round++) {
            assertOneWins("I1-" + round, "I2-" + round, "E-" + round, "E-" + round, 100 + round, 200 + round);
            assertOneWins("P1-" + round, "P2-" + round, "P1-" + round, "P2-" + round, 300 + round, 300 + round);
        }
    }

    private void assertOneWins(String first, String second, String firstId, String secondId, long firstPayment,
            long secondPayment) throws Exception {
        putOrder(first, SAMPLE);
        putOrder(second, SAMPLE);

        List<Response> responses = concurrently(List.of(
                () -> send(paid(firstId, first, firstPayment)),
                () -> send(paid(secondId, second, secondPayment))));

        assertThat(responses).extracting(Response::status).containsExactlyInAnyOrder(200, 422);
        boolean firstWon = responses.get(0).status() == 200;
        assertOrder(firstWon ? first : second, "PAID", 0, 1);
        String loser = firstWon ? second : first;
        assertOrder(loser, "PAYMENT_PENDING", 0, 0);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM inbox_event i JOIN orders o ON o.id = i.order_id WHERE o.order_ref = ?
                """, Long.class, loser)).isZero();
        assertThat(responses.get(firstWon ? 1 : 0).code()).isEqualTo("EVENT_REJECTED");
    }

    @Test
    void rejectionsLeaveOrderUnchanged() throws Exception {
        putOrder("O-1", SAMPLE);
        send(paid("E-1", "O-1", 10));
        var stored = row("O-1");

        assertRejected(send(paid("E-9", "none", 10)), 404, "ORDER_NOT_FOUND");
        assertRejected(send(paid("E-9", "O-1", 10).replace("\"ONLINE\"", "\"POS\"")), 404, "ORDER_NOT_FOUND");
        assertRejected(send(cancel("E-9", "O-1", 10, 3, 1_000, 0, 1_000, "\"B\"")), 409, "SEQUENCE_GAP");
        assertRejected(send(cancel("E-9", "O-1", 10, 1, 1_000, 0, 1_000, "\"B\"")), 422, "EVENT_REJECTED");
        assertRejected(send(cancel("E-9", "O-1", 11, 2, 1_000, 0, 1_000, "\"B\"")), 422, "EVENT_REJECTED");
        assertRejected(send(cancel("E-9", "O-1", 10, 2, 1_000, 0, 1_000, "\"b\"")), 422, "EVENT_REJECTED");
        assertRejected(send(cancel("E-9", "O-1", 10, 2, 1_000, 0, 1_000, "\"B\"")
                .replace(registrationId("O-1"), "other")), 422, "EVENT_REJECTED");

        assertThat(row("O-1")).isEqualTo(stored);
        assertThat(canceledItems("O-1")).isEmpty();
        assertThat(countInbox()).isEqualTo(1);
    }

    /** O-13 */
    @Test
    void paidFillsRegisteredAt() throws Exception {
        respondWith(registration -> 500);
        assertThat(putOrder("O-1", SAMPLE).status()).isEqualTo(503);
        assertThat(row("O-1").get("registered_at")).isNull();

        assertApplied(send(paid("E-1", "O-1", 10)));

        assertThat(row("O-1").get("registered_at")).isNotNull();
        assertThat(getOrder("O-1").body().path("registered").asBoolean()).isTrue();
    }

    @Test
    void paidKeepsRegisteredAt() throws Exception {
        putOrder("O-1", SAMPLE);
        Object registeredAt = row("O-1").get("registered_at");

        assertApplied(send(paid("E-1", "O-1", 10)));

        assertThat(row("O-1").get("registered_at")).isNotNull().isEqualTo(registeredAt);
    }

    @Test
    void itemRefsAreExact() throws Exception {
        putOrder("O-1", """
                {"memberId":1,"amount":85000,"couponDiscount":0,
                 "items":[{"itemRef":"가\\"😀","listAmount":25000,"productDiscount":0},
                          {"itemRef":"a","listAmount":30000,"productDiscount":0},
                          {"itemRef":"A","listAmount":30000,"productDiscount":0}]}""");
        send(paid("E-1", "O-1", 10));

        assertApplied(send(cancel("E-2", "O-1", 10, 2, 30_000, 0, 30_000, "\"a\"")));
        assertThat(canceledItems("O-1")).containsExactly("a");

        assertApplied(send(cancel("E-3", "O-1", 10, 3, 25_000, 0, 55_000, "\"가\\\"😀\"")));
        assertThat(canceledItems("O-1")).containsExactly("가\"😀", "a");
    }

    /** O-15 */
    @Test
    void tokens() throws Exception {
        putOrder("O-1", SAMPLE);
        String event = paid("E-1", "O-1", 10);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                request(event),
                request(event).header("X-Service-Token", "wrong"),
                request(event).header("X-Service-Token", EVENT_TOKEN, EVENT_TOKEN),
                request(event).header("X-Service-Token", CLIENT_TOKEN),
                request(event).header("X-Service-Token", REGISTRATION_TOKEN),
                request(event).header("X-Client-Token", EVENT_TOKEN)}) {
            assertRejected(perform(request), 401, "UNAUTHENTICATED");
        }
        TokenInterceptor unconfigured = new TokenInterceptor("X-Service-Token", "", jsonMapper);
        MockHttpServletRequest empty = new MockHttpServletRequest();
        empty.addHeader("X-Service-Token", "");
        assertThat(unconfigured.preHandle(empty, new MockHttpServletResponse(), new Object())).isFalse();

        assertOrder("O-1", "PAYMENT_PENDING", 0, 0);
        assertThat(countInbox()).isZero();
    }

    /** O-13 */
    @Test
    void paidAfterLostRegistrationResponse() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        respondWith(registration -> {
            release.await(30, TimeUnit.SECONDS);
            return 201;
        });
        Response lost = putOrder("O-1", SAMPLE);
        release.countDown();
        assertThat(lost.status()).isEqualTo(503);
        String sent = jsonMapper.readTree(registrations().get(0).body()).path("registrationId").asString();
        respondWith(registration -> 200);

        assertApplied(send(paid("E-1", "O-1", 10, sent)));
        assertOrder("O-1", "PAID", 0, 1);
        Response again = putOrder("O-1", SAMPLE);

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().path("status").asString()).isEqualTo("PAID");
        assertThat(again.body().path("registered").asBoolean()).isTrue();
        assertThat(registrations()).hasSize(1);
        assertOrder("O-1", "PAID", 0, 1);
    }

    @Test
    void malformed() throws Exception {
        putOrder("O-1", SAMPLE);
        String paid = paid("E-1", "O-1", 10);
        String cancel = cancel("E-1", "O-1", 10, 1, 1_000, 0, 1_000, "\"B\"");
        String noCancel = paid.replace("PAYMENT_PAID", "PAYMENT_CANCELED");
        String[] bodies = {
                "", "null", "[]", "[" + paid + "]", "{", paid + "{}",
                paid.replace("PAYMENT_PAID", "PAYMENT_REFUNDED"),
                paid.replace("\"PAYMENT_PAID\"", "0"),
                noCancel,
                cancel.replace("PAYMENT_CANCELED", "PAYMENT_PAID"),
                paid.replace("\"eventId\":\"E-1\",", ""),
                paid.replace("\"E-1\"", "\"\""),
                paid.replace("\"E-1\"", "\"" + "e".repeat(65) + "\""),
                paid.replace("\"E-1\"", "\"E\\n1\""),
                paid.replace("\"sequence\":1", "\"sequence\":0"),
                paid.replace("\"sequence\":1", "\"sequence\":\"1\""),
                paid.replace("\"sequence\":1", "\"sequence\":1.5"),
                paid.replace("\"sequence\":1", "\"sequence\":1,\"sequence\":1"),
                paid.replace("2026-01-02T03:04:05.123456Z", "어제"),
                paid.replace("\"paymentId\":10", "\"paymentId\":0"),
                paid.replace("\"ONLINE\"", "\"WEB\""),
                paid.replace("\"O-1\"", "\"주문\""),
                paid.replace("\"" + registrationId("O-1") + "\"", "\" \""),
                paid.replace("\"amount\":85000", "\"amount\":null"),
                cancel.replace("\"cancelId\":3", "\"cancelId\":0"),
                cancel.replace("\"cardAmount\":1000,", ""),
                cancel.replace("\"pointAmount\":0,", ""),
                cancel.replace("\"canceledTotal\":1000", "\"canceledTotal\":null"),
                cancel.replace("[\"B\"]", "null"),
                cancel.replace("[\"B\"]", "[null]"),
                cancel.replace("[\"B\"]", "[1]"),
                paid + " ".repeat(1024 * 1024)};

        for (String body : bodies) {
            Response response = send(body);

            assertThat(response.status()).as(body.strip()).isEqualTo(400);
            assertThat(response.code()).isEqualTo("INVALID_EVENT");
        }
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                post("/v1/payment-events").content(paid),
                post("/v1/payment-events").contentType(MediaType.TEXT_PLAIN).content(paid)}) {
            assertRejected(perform(request.header("X-Service-Token", EVENT_TOKEN)), 400, "INVALID_EVENT");
        }
        assertOrder("O-1", "PAYMENT_PENDING", 0, 0);
        assertThat(countInbox()).isZero();
    }

    /** 결제가 필드를 먼저 더해 배포해도 이벤트가 격리되지 않는다. */
    @Test
    void ignoresUnknownFields() throws Exception {
        putOrder("O-1", SAMPLE);

        assertApplied(send(paid("E-1", "O-1", 10).replace("\"sequence\":1", "\"sequence\":1,\"extra\":1")));
        assertApplied(send(cancel("E-2", "O-1", 10, 2, 26_000, 8_000, 34_000, "\"B\"")
                .replace("\"cancelId\":3", "\"cancelId\":3,\"extra\":{\"a\":[1]}")));

        assertOrder("O-1", "PARTIALLY_CANCELED", 34_000, 2);
    }

    /** 취소 품목이 많아 등록의 상한(128KB)을 넘는 본문도 받는다. */
    @Test
    void acceptsBodyUpToOneMegabyte() throws Exception {
        putOrder("O-1", SAMPLE);

        assertApplied(send(paid("E-1", "O-1", 10) + " ".repeat(900_000)));
    }

    @Test
    void failureRollsBackInbox() throws Exception {
        putOrder("O-1", SAMPLE);
        String event = paid("E-1", "O-1", 10);
        // 주문 갱신만 실패하게 만든다
        jdbc.execute("ALTER TABLE orders ADD CONSTRAINT chk_test_block CHECK (status <> 'PAID')");
        try {
            assertThatThrownBy(() -> send(event)).hasStackTraceContaining("chk_test_block");
        } finally {
            jdbc.execute("ALTER TABLE orders DROP CHECK chk_test_block");
        }
        assertThat(countInbox()).isZero();
        assertOrder("O-1", "PAYMENT_PENDING", 0, 0);

        assertApplied(send(event));
        assertOrder("O-1", "PAID", 0, 1);
    }

    private String paid(String eventId, String orderRef, long paymentId) {
        return paid(eventId, orderRef, paymentId, registrationId(orderRef));
    }

    private static String paid(String eventId, String orderRef, long paymentId, String registrationId) {
        return """
                {"eventId":"%s","type":"PAYMENT_PAID","sequence":1,"occurredAt":"2026-01-02T03:04:05.123456Z",\
                "paymentId":%d,"channel":"ONLINE","orderRef":"%s","registrationId":"%s","amount":85000}"""
                .formatted(eventId, paymentId, orderRef, registrationId);
    }

    private String cancel(String eventId, String orderRef, long paymentId, long sequence, long card, long point,
            long total, String itemRefs) {
        return """
                {"eventId":"%s","type":"PAYMENT_CANCELED","sequence":%d,"occurredAt":"2026-01-02T03:04:05.123456Z",\
                "paymentId":%d,"channel":"ONLINE","orderRef":"%s","registrationId":"%s","amount":85000,\
                "cancel":{"cancelId":3,"cardAmount":%d,"pointAmount":%d,"itemRefs":[%s],"canceledTotal":%d}}"""
                .formatted(eventId, sequence, paymentId, orderRef, registrationId(orderRef), card, point, itemRefs,
                        total);
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post("/v1/payment-events").contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
    }

    private Response send(String body) throws Exception {
        return perform(request(body).header("X-Service-Token", EVENT_TOKEN));
    }

    private static <T> List<T> concurrently(List<Callable<T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertApplied(Response response) {
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
    }

    private static void assertRejected(Response response, int status, String code) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.code()).isEqualTo(code);
    }

    private void assertOrder(String orderRef, String status, long canceledAmount, long lastSequence) {
        assertThat(row(orderRef)).containsEntry("status", status).containsEntry("canceled_amount", canceledAmount)
                .containsEntry("last_sequence", lastSequence);
    }

    private java.util.Map<String, Object> row(String orderRef) {
        return jdbc.queryForMap("SELECT * FROM orders WHERE order_ref = ?", orderRef);
    }

    private List<String> canceledItems(String orderRef) {
        return jdbc.queryForList("""
                SELECT i.item_ref FROM order_item i JOIN orders o ON o.id = i.order_id
                WHERE o.order_ref = ? AND i.canceled_at IS NOT NULL ORDER BY i.id
                """, String.class, orderRef);
    }

    private long countInbox() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM inbox_event", Long.class);
    }

    private String registrationId(String orderRef) {
        return jdbc.queryForList("SELECT registration_id FROM orders WHERE order_ref = ?", String.class, orderRef)
                .stream().findFirst().orElse("none");
    }
}
