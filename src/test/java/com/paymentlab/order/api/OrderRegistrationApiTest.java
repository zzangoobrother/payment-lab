package com.paymentlab.order.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LockWaits;
import com.paymentlab.support.TestCallers;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 결제의 주문 등록 API(Phase 6c 설계 5.2). 검증의 입력은 주문 서비스의 OrderContentTest·OrderApiTest와 같다. */
@AutoConfigureMockMvc
class OrderRegistrationApiTest extends IntegrationTest {

    private static final long MAX = Long.MAX_VALUE;
    private static final String REGISTRATION_ID = "0f8fad5b-d9cb-469f-a165-70867728950e";

    /** 설계 5.2의 예시 본문. */
    private static final String SAMPLE = """
            {"memberId":1,"amount":85000,"couponDiscount":5000,
             "items":[{"itemRef":"A","listAmount":60000,"productDiscount":6000},
                      {"itemRef":"B","listAmount":40000,"productDiscount":4000}]}""";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    DataSource dataSource;

    private record Response(int status, JsonNode body) {
        String code() {
            return body.path("code").asString();
        }
    }

    private static String order(String memberId, String amount, String coupon, String items) {
        return "{\"memberId\":%s,\"amount\":%s,\"couponDiscount\":%s,\"items\":[%s]}"
                .formatted(memberId, amount, coupon, items);
    }

    private static String item(String itemRef, long listAmount, long productDiscount) {
        return "{\"itemRef\":\"%s\",\"listAmount\":%d,\"productDiscount\":%d}"
                .formatted(itemRef, listAmount, productDiscount);
    }

    /** 객체인 본문의 맨 앞에 registrationId를 더한다. 객체가 아닌 본문은 그대로 둔다. */
    private static String registered(String body, String registrationId) {
        String field = "\"registrationId\":\"" + registrationId + "\"";
        if (body.equals("{}")) {
            return "{" + field + "}";
        }
        return body.replaceFirst("^\\{", "{" + field + ",");
    }

    private static MockHttpServletRequestBuilder request(String channel, String orderRef, String body) {
        return put("/v1/internal/orders/{channel}/{orderRef}", channel, orderRef)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
    }

    private Response perform(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        byte[] content = response.getContentAsByteArray();
        return new Response(response.getStatus(),
                content.length == 0 ? jsonMapper.createObjectNode() : jsonMapper.readTree(content));
    }

    /** 본문을 그대로 보낸다. */
    private Response send(String orderRef, String body) throws Exception {
        return perform(request("ONLINE", orderRef, body).header("X-Service-Token", REGISTRATION_TOKEN));
    }

    private Response register(String orderRef, String body) throws Exception {
        return send(orderRef, registered(body, REGISTRATION_ID));
    }

    private long countOrders() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Long.class);
    }

    /** 주문과 품목의 모든 값. 바뀌지 않았는지 비교한다. */
    private List<String> storedRows() {
        List<String> rows = new ArrayList<>(jdbcTemplate.queryForList("SELECT CONCAT_WS('|', id, order_ref,"
                + " channel, member_id, amount, coupon_discount, IFNULL(registration_id, '-'),"
                + " IFNULL(active_payment_id, '-'), created_at) FROM orders ORDER BY id", String.class));
        rows.addAll(jdbcTemplate.queryForList("SELECT CONCAT_WS('|', order_id, item_ref, list_amount,"
                + " product_discount) FROM order_item ORDER BY order_id, item_ref", String.class));
        return rows;
    }

    private Response payByCard(String orderRef, long amount) throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[{\"method\":\"CARD\","
                + "\"amount\":" + amount + "}],\"authToken\":\"mock-approve\"}";
        return perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .header("Idempotency-Key", "K-" + orderRef)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String paymentRegistrationId(String orderRef) {
        return jdbcTemplate.queryForObject("SELECT order_registration_id FROM payment WHERE order_ref = ?",
                String.class, orderRef);
    }

    @Test
    void registers() throws Exception {
        Response response = register("O-1", SAMPLE);

        assertThat(response.status()).isEqualTo(201);
        assertThat(jdbcTemplate.queryForList("SELECT CONCAT_WS('|', channel, order_ref, member_id, amount,"
                + " coupon_discount, registration_id) FROM orders", String.class))
                .containsExactly("ONLINE|O-1|1|85000|5000|" + REGISTRATION_ID);
        assertThat(jdbcTemplate.queryForList("SELECT CONCAT_WS('|', item_ref, list_amount, product_discount)"
                + " FROM order_item ORDER BY item_ref", String.class))
                .containsExactly("A|60000|6000", "B|40000|4000");

        assertThat(payByCard("O-1", 85_000).status()).isEqualTo(201);
        assertThat(paymentRegistrationId("O-1")).isEqualTo(REGISTRATION_ID);
    }

    @Test
    void unregisteredOrderLeavesPaymentRegistrationIdNull() throws Exception {
        testOrders.create("O-1", Channel.ONLINE, 1_000);

        assertThat(payByCard("O-1", 1_000).status()).isEqualTo(201);

        assertThat(paymentRegistrationId("O-1")).isNull();
    }

    @Test
    void sameContent() throws Exception {
        register("O-1", SAMPLE);
        String reordered = order("1", "85000", "5000", item("B", 40_000, 4_000) + "," + item("A", 60_000, 6_000));
        List<String> before = storedRows();

        assertThat(register("O-1", reordered).status()).isEqualTo(200);
        assertThat(storedRows()).isEqualTo(before);

        assertThat(payByCard("O-1", 85_000).status()).isEqualTo(201);
        List<String> paid = storedRows();

        assertThat(register("O-1", SAMPLE).status()).isEqualTo(200);
        assertThat(storedRows()).isEqualTo(paid);
    }

    @Test
    void conflicts() throws Exception {
        String base = order("1", "30", "0", item("a", 10, 0) + "," + item("b", 20, 0));
        assertThat(register("O-1", base).status()).isEqualTo(201);
        List<String> before = storedRows();

        List<Response> responses = new ArrayList<>();
        responses.add(send("O-1", registered(base, UUID.randomUUID().toString())));
        for (String different : new String[] {
                order("1", "30", "0", item("A", 10, 0) + "," + item("b", 20, 0)),
                order("2", "30", "0", item("a", 10, 0) + "," + item("b", 20, 0)),
                order("1", "29", "1", item("a", 10, 0) + "," + item("b", 20, 0)),
                order("1", "31", "0", item("a", 11, 0) + "," + item("b", 20, 0)),
                order("1", "30", "0", item("a", 11, 1) + "," + item("b", 20, 0)),
                order("1", "30", "0", "")}) {
            responses.add(register("O-1", different));
        }

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.status()).isEqualTo(409);
            assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
        });
        assertThat(storedRows()).isEqualTo(before);
    }

    /** 품목이 없으면 합계 검증에 걸리지 않으므로 금액만 다른 요청을 만들 수 있다. */
    @Test
    void differentAmountAloneIsConflict() throws Exception {
        assertThat(register("O-1", order("1", "10", "0", "")).status()).isEqualTo(201);

        Response response = register("O-1", order("1", "11", "0", ""));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
    }

    @Test
    void existingSqlOrderIsAlwaysDifferent() throws Exception {
        testOrders.create("O-1", Channel.ONLINE, 10);

        Response response = register("O-1", order("1", "10", "0", ""));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
        assertThat(jdbcTemplate.queryForObject("SELECT registration_id FROM orders", String.class)).isNull();
    }

    @Test
    void reusedRegistrationIdOnAnotherOrderNumberIsConflict() throws Exception {
        register("O-1", SAMPLE);

        Response response = register("O-2", SAMPLE);

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
        assertThat(countOrders()).isEqualTo(1);
    }

    @Test
    void sameNumberOnAnotherChannelIsAnotherOrder() throws Exception {
        register("O-1", SAMPLE);

        Response response = perform(request("POS", "O-1", registered(SAMPLE, UUID.randomUUID().toString()))
                .header("X-Service-Token", REGISTRATION_TOKEN));

        assertThat(response.status()).isEqualTo(201);
    }

    @Test
    void concurrent() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(10);
        try {
            List<Future<Integer>> futures = IntStream.range(0, 10)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return register("O-1", SAMPLE).status();
                    }))
                    .toList();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(60, TimeUnit.SECONDS));
            }

            assertThat(statuses).containsExactlyInAnyOrder(201, 200, 200, 200, 200, 200, 200, 200, 200, 200);
            assertThat(countOrders()).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM order_item", Long.class)).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * 같은 행을 커밋하지 않은 채 쥐고 있다가 풀어, 읽을 때는 없던 주문에 유일 제약에서 지는 경로를 반드시 지나게 한다.
     */
    private Response registerAgainstUncommitted(String heldOrderRef, String heldRegistrationId, long heldAmount,
            String orderRef, String body) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement insert = holder.prepareStatement("INSERT INTO orders (order_ref, channel,"
                    + " member_id, amount, registration_id, created_at) VALUES (?, 'ONLINE', 1, ?, ?, NOW(6))")) {
                insert.setString(1, heldOrderRef);
                insert.setLong(2, heldAmount);
                insert.setString(3, heldRegistrationId);
                insert.executeUpdate();
            }
            Future<Response> response = executor.submit(() -> register(orderRef, body));
            LockWaits.await("orders", 1);
            holder.commit();
            holder.setAutoCommit(true);
            return response.get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void loserOfUniqueConstraintComparesInNewTransaction() throws Exception {
        String body = order("1", "10", "0", "");

        Response same = registerAgainstUncommitted("O-1", REGISTRATION_ID, 10, "O-1", body);
        Response different = registerAgainstUncommitted("O-2", UUID.randomUUID().toString(), 10, "O-2", body);

        assertThat(same.status()).isEqualTo(200);
        assertThat(different.status()).isEqualTo(409);
        assertThat(different.code()).isEqualTo("ORDER_CONFLICT");
    }

    @Test
    void loserOfRegistrationIdConstraintIsConflict() throws Exception {
        Response response = registerAgainstUncommitted("O-1", REGISTRATION_ID, 10, "O-2",
                order("1", "10", "0", ""));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
        assertThat(countOrders()).isEqualTo(1);
    }

    @Test
    void acceptsSampleAndBoundaries() throws Exception {
        String hundred = IntStream.range(0, 100).mapToObj(i -> item("i" + i, 1, 0)).collect(Collectors.joining(","));
        String[] bodies = {
                SAMPLE,
                order("1", "1000", "0", ""),
                order("1", String.valueOf(MAX), "0", item("A", MAX, 0)),
                // 64자는 코드 포인트로 센다
                order("1", "10", "0", item("😀".repeat(64), 10, 0)),
                // 전액 할인 품목
                order("1", "10", "0", item("A", 10, 0) + "," + item("B", 5, 5)),
                order("1", "100", "0", hundred),
                // 대소문자, 악센트, 끝 공백만 다른 품목 번호는 서로 다른 품목이다
                order("1", "4", "0", item("a", 1, 0) + "," + item("A", 1, 0) + "," + item("á", 1, 0) + ","
                        + item("a ", 1, 0))};

        for (int i = 0; i < bodies.length; i++) {
            String registrationId = UUID.randomUUID().toString();
            String body = registered(bodies[i], registrationId);

            assertThat(send("O-" + i, body).status()).as(bodies[i]).isEqualTo(201);
            // 저장한 값이 바뀌지 않았으면 다시 보낸 것이 같은 내용이다
            assertThat(send("O-" + i, body).status()).as(bodies[i]).isEqualTo(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "null",
            "[]",
            "{",
            "{\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":null}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[null]}",
            "{\"memberId\":0,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":-1,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":0,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":-1,\"items\":[]}",
            "{\"memberId\":1,\"amount\":9223372036854775808,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":true,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[]} {}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[{\"listAmount\":10,\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":1,\"listAmount\":10,\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"listAmount\":10}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"listAmount\":10,\"productDiscount\":0,\"x\":1}]}",
    })
    void rejectsMalformedBody(String body) throws Exception {
        assertInvalid(register("O-1", body), body);
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsInvalidItems() throws Exception {
        for (String items : new String[] {
                item("", 10, 0), item("   ", 10, 0), item("a".repeat(65), 10, 0), item("\\ud800", 10, 0),
                item("A", 5, 0) + "," + item("A", 5, 0), item("A", 0, 0), item("A", 10, -1), item("A", 10, 11)}) {
            assertInvalid(register("O-1", order("1", "10", "0", items)), items);
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsLooseJson() throws Exception {
        String hundredOne = IntStream.range(0, 101).mapToObj(i -> item("i" + i, 1, 0))
                .collect(Collectors.joining(","));
        for (String body : new String[] {
                SAMPLE.replace("\"memberId\":1", "\"memberId\":1,\"extra\":1"),
                SAMPLE.replace("85000", "85000.5"),
                SAMPLE.replace("85000", "\"85000\""),
                SAMPLE.replace("\"memberId\":1", "\"memberId\":1,\"memberId\":1"),
                order("1", "101", "0", hundredOne),
                SAMPLE + " ".repeat(200_000)}) {
            assertInvalid(register("O-1", body), body.substring(0, Math.min(100, body.length())));
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsMismatchedTotals() throws Exception {
        for (String body : new String[] {
                SAMPLE.replace("85000", "85001"),
                order("1", "11", "0", item("A", 10, 0)),
                order("1", "10", "1", item("A", 10, 0)),
                // 쿠폰이 합보다 크다
                order("1", "1", "11", item("A", 10, 0)),
                // 할인 후 합이 Long.MAX_VALUE + 1
                order("1", "10", "0", item("A", MAX, 0) + "," + item("B", 1, 0)),
                // 품목 없이 쿠폰 1원
                order("1", "10", "1", "")}) {
            Response response = register("O-1", body);

            assertThat(response.status()).as(body).isEqualTo(422);
            assertThat(response.code()).as(body).isEqualTo("AMOUNT_MISMATCH");
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsInvalidRegistrationId() throws Exception {
        String body = order("1", "10", "0", "");
        for (String invalid : new String[] {
                body,
                body.replaceFirst("\\{", "{\"registrationId\":null,"),
                body.replaceFirst("\\{", "{\"registrationId\":1,"),
                registered(body, ""),
                registered(body, "not-a-uuid"),
                registered(body, "0f8fad5bd9cb469fa16570867728950e"),
                registered(body, "1-1-1-1-1"),
                registered(body, REGISTRATION_ID + " "),
                registered(body, "g" + REGISTRATION_ID.substring(1))}) {
            assertInvalid(send("O-1", invalid), invalid);
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void rejectsInvalidPathAndContentType() throws Exception {
        String body = registered(SAMPLE, REGISTRATION_ID);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                request("online", "O-1", body),
                request("WEB", "O-1", body),
                request("ONLINE", "a".repeat(65), body),
                request("ONLINE", "주문1", body),
                put("/v1/internal/orders/ONLINE/O-1").contentType(MediaType.TEXT_PLAIN).content(body),
                put("/v1/internal/orders/ONLINE/O-1").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .content(body),
                put("/v1/internal/orders/ONLINE/O-1").content(body)}) {
            assertInvalid(perform(request.header("X-Service-Token", REGISTRATION_TOKEN)), "path or content type");
        }
        assertThat(countOrders()).isZero();
    }

    @Test
    void emptyConfiguredTokenRejectsEverything() {
        for (String configured : new String[] {"", "  ", null}) {
            OrderRegistrationAuthInterceptor interceptor =
                    new OrderRegistrationAuthInterceptor(configured, jsonMapper);
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Service-Token", configured == null ? "" : configured);
            MockHttpServletResponse response = new MockHttpServletResponse();

            assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
        }
    }

    private static void assertInvalid(Response response, String description) {
        assertThat(response.status()).as(description).isEqualTo(400);
        assertThat(response.code()).as(description).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void tokens() throws Exception {
        String body = registered(SAMPLE, REGISTRATION_ID);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[] {
                request("ONLINE", "O-1", body),
                request("ONLINE", "O-1", body).header("X-Service-Token", "wrong"),
                request("ONLINE", "O-1", body).header("X-Service-Token", REGISTRATION_TOKEN + " "),
                request("ONLINE", "O-1", body).header("X-Service-Token", REGISTRATION_TOKEN, REGISTRATION_TOKEN),
                request("ONLINE", "O-1", body).header("X-Service-Token", ONLINE_TOKEN),
                request("ONLINE", "O-1", body).header("X-Service-Token", POS_TOKEN),
                request("ONLINE", "O-1", body).header("X-Service-Token", OPS_TOKEN),
                request("ONLINE", "O-1", body).header("X-Client-Token", ONLINE_TOKEN).header("X-Member-Id", "1"),
                request("ONLINE", "O-1", body).header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", "op-1"),
                request("ONLINE", "O-1", body).header("X-Client-Token", REGISTRATION_TOKEN)}) {
            Response response = perform(request);

            assertThat(response.status()).isEqualTo(401);
            assertThat(response.code()).isEqualTo("UNAUTHENTICATED");
        }
        assertThat(countOrders()).isZero();

        // 등록의 비밀값으로는 결제 API와 운영 API에 들어갈 수 없다
        assertThat(perform(get("/v1/payments/1").header("X-Client-Token", REGISTRATION_TOKEN)
                .header("X-Member-Id", "1")).status()).isEqualTo(401);
        assertThat(perform(get("/v1/ops/recovery-tasks").header("X-Ops-Token", REGISTRATION_TOKEN)
                .header("X-Operator-Id", "op-1")).status()).isEqualTo(401);
    }
}
