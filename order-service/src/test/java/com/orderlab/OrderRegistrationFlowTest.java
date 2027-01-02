package com.orderlab;

import static org.assertj.core.api.Assertions.assertThat;

import com.orderlab.support.OrderIntegrationTest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class OrderRegistrationFlowTest extends OrderIntegrationTest {

    @Test
    void createsAndRegisters() throws Exception {
        String body = """
                {"memberId":7,"amount":60,"couponDiscount":0,
                 "items":[{"itemRef":"b","listAmount":10,"productDiscount":0},
                          {"itemRef":"B","listAmount":20,"productDiscount":0},
                          {"itemRef":"한글 \\"따옴표\\" 😀","listAmount":30,"productDiscount":0}]}""";

        Response response = putOrder("O-1", body);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body()).isEqualTo(jsonMapper.readTree("""
                {"channel":"ONLINE","orderRef":"O-1","memberId":7,"amount":60,"couponDiscount":0,
                 "status":"PAYMENT_PENDING","paymentId":null,"canceledAmount":0,"registered":true,
                 "items":[{"itemRef":"b","listAmount":10,"productDiscount":0,"canceled":false},
                          {"itemRef":"B","listAmount":20,"productDiscount":0,"canceled":false},
                          {"itemRef":"한글 \\"따옴표\\" 😀","listAmount":30,"productDiscount":0,"canceled":false}]}"""));
        assertThat(getOrder("O-1").body()).isEqualTo(response.body());
        assertThat(registrations()).singleElement().satisfies(registration -> {
            assertThat(registration.method()).isEqualTo("PUT");
            assertThat(registration.path()).isEqualTo("/v1/internal/orders/ONLINE/O-1");
            assertThat(registration.serviceTokens()).containsExactly(REGISTRATION_TOKEN);
            JsonNode sent = jsonMapper.readTree(registration.body());
            String registrationId = sent.path("registrationId").asString();
            assertThat(UUID.fromString(registrationId)).hasToString(registrationId);
            assertThat(registrationId).isEqualTo(registrationId("O-1"));
            JsonNode expected = jsonMapper.readTree(body);
            ((tools.jackson.databind.node.ObjectNode) expected).put("registrationId", registrationId);
            assertThat(sent).isEqualTo(expected);
        });
    }

    /** 결제를 부르는 동안 주문은 이미 커밋돼 있고 행 잠금이 없다. */
    @Test
    void callsPaymentOutsideTransaction() throws Exception {
        List<String> seen = new ArrayList<>();
        respondWith(registration -> {
            try (Connection connection = newConnection()) {
                connection.setAutoCommit(false);
                var rows = connection.createStatement()
                        .executeQuery("SELECT order_ref FROM orders FOR UPDATE NOWAIT");
                while (rows.next()) {
                    seen.add(rows.getString(1));
                }
                connection.rollback();
            }
            return 201;
        });

        assertThat(putOrder("O-1", SAMPLE).status()).isEqualTo(201);
        assertThat(seen).containsExactly("O-1");
    }

    @Test
    void lostResponseThenRetry() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        respondWith(registration -> {
            release.await(30, TimeUnit.SECONDS);
            return 201;
        });

        long started = System.nanoTime();
        Response lost = putOrder("O-1", SAMPLE);
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        release.countDown();

        assertThat(lost.status()).isEqualTo(503);
        assertThat(lost.code()).isEqualTo("PAYMENT_REGISTRATION_PENDING");
        // 읽기 제한 2초
        assertThat(waited).isBetween(1_900L, 10_000L);
        assertThat(getOrder("O-1").body().path("registered").asBoolean()).isFalse();

        respondWith(registration -> 200);
        Response retried = putOrder("O-1", SAMPLE);

        assertThat(retried.status()).isEqualTo(200);
        assertThat(retried.body().path("registered").asBoolean()).isTrue();
        assertThat(registrations()).hasSize(2);
        assertThat(registrations()).extracting(Registration::body).containsOnly(registrations().get(0).body());
        assertThat(countOrders()).isEqualTo(1);
    }

    @Test
    void alreadyRegisteredDoesNotCallAgain() throws Exception {
        putOrder("O-1", SAMPLE);

        Response again = putOrder("O-1", SAMPLE);

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().path("registered").asBoolean()).isTrue();
        assertThat(registrations()).hasSize(1);
    }

    @Test
    void rejectedByPayment() throws Exception {
        for (int status : new int[] {409, 400, 422}) {
            respondWith(registration -> status);

            Response response = putOrder("R-" + status, SAMPLE);

            assertThat(response.status()).as("%d", status).isEqualTo(409);
            assertThat(response.code()).isEqualTo("REGISTRATION_REJECTED");
            assertThat(getOrder("R-" + status).body().path("registered").asBoolean()).isFalse();
        }
        for (int status : new int[] {401, 500, 503, 404, 302, 204}) {
            respondWith(registration -> status);

            Response response = putOrder("P-" + status, SAMPLE);

            assertThat(response.status()).as("%d", status).isEqualTo(503);
            assertThat(response.code()).isEqualTo("PAYMENT_REGISTRATION_PENDING");
            assertThat(getOrder("P-" + status).body().path("registered").asBoolean()).isFalse();
        }
    }

    @Test
    void concurrentSameRef() throws Exception {
        // 겹치는 시점은 실행마다 달라 여러 번 돌린다
        for (int round = 0; round < 5; round++) {
            String orderRef = "C-" + round;
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService executor = Executors.newFixedThreadPool(10);
            List<Integer> statuses = new ArrayList<>();
            try {
                List<Future<Integer>> futures = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    futures.add(executor.submit(() -> {
                        start.await();
                        return putOrder(orderRef, SAMPLE).status();
                    }));
                }
                start.countDown();
                for (Future<Integer> future : futures) {
                    statuses.add(future.get(30, TimeUnit.SECONDS));
                }
            } finally {
                executor.shutdownNow();
            }

            assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 200);
            assertThat(countOrders()).isEqualTo(round + 1);
            assertThat(registrations()).filteredOn(r -> r.path().endsWith("/" + orderRef))
                    .extracting(r -> jsonMapper.readTree(r.body()).path("registrationId").asString())
                    .containsOnly(registrationId(orderRef));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_item", Long.class)).isEqualTo(10);
    }

    /** 조회 때는 없던 주문을 다른 트랜잭션이 먼저 커밋해 유일 제약에서 진 경우. */
    @Test
    void losesInsertRace() throws Exception {
        Response same = putWhileOtherInsertIsUncommitted("L-1", SAMPLE);

        assertThat(same.status()).isEqualTo(200);
        assertThat(same.body().path("registered").asBoolean()).isTrue();
        assertThat(registrations()).singleElement().satisfies(r ->
                assertThat(jsonMapper.readTree(r.body()).path("registrationId").asString()).isEqualTo("other-L-1"));

        Response different = putWhileOtherInsertIsUncommitted("L-2",
                SAMPLE.replace("\"memberId\":1", "\"memberId\":2"));

        assertThat(different.status()).isEqualTo(409);
        assertThat(different.code()).isEqualTo("ORDER_CONFLICT");
        assertThat(registrations()).hasSize(1);
    }

    private Response putWhileOtherInsertIsUncommitted(String orderRef, String body) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection other = newConnection(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.executeUpdate("""
                    INSERT INTO orders (channel, order_ref, registration_id, member_id, amount, coupon_discount,
                                        status, created_at, updated_at)
                    VALUES ('ONLINE', '%1$s', 'other-%1$s', 1, 85000, 5000, 'PAYMENT_PENDING', NOW(6), NOW(6))
                    """.formatted(orderRef));
            statement.executeUpdate("""
                    INSERT INTO order_item (order_id, item_ref, list_amount, product_discount)
                    SELECT id, 'A', 60000, 6000 FROM orders WHERE order_ref = '%1$s'
                    UNION ALL SELECT id, 'B', 40000, 4000 FROM orders WHERE order_ref = '%1$s'
                    """.formatted(orderRef));
            Future<Response> response = executor.submit(() -> putOrder(orderRef, body));
            awaitLockWait();
            other.commit();
            return response.get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 다른 트랜잭션이 행 잠금을 기다릴 때까지 기다린다. */
    private void awaitLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try (Connection connection = newConnection(); Statement statement = connection.createStatement()) {
            while (System.nanoTime() < deadline) {
                var rows = statement.executeQuery(
                        "SELECT COUNT(*) FROM information_schema.processlist WHERE info LIKE 'INSERT INTO orders%'");
                rows.next();
                if (rows.getInt(1) > 0) {
                    return;
                }
                Thread.sleep(50);
            }
        }
        throw new AssertionError("삽입이 잠금에서 기다리지 않았다");
    }

    @Test
    void differentContent() throws Exception {
        putOrder("O-1", SAMPLE);
        JsonNode stored = getOrder("O-1").body();

        Response response = putOrder("O-1", SAMPLE.replace("\"itemRef\":\"A\"", "\"itemRef\":\"a\""));

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.code()).isEqualTo("ORDER_CONFLICT");
        assertThat(getOrder("O-1").body()).isEqualTo(stored);
        assertThat(registrations()).hasSize(1);
    }

    @Test
    void eventBeforeRegistrationResponse() throws Exception {
        respondWith(registration -> {
            // 등록 응답을 붙든 사이에 결제 이벤트가 반영된 상황
            jdbc.update("""
                    UPDATE orders SET status = 'PAID', payment_id = 10, last_sequence = 1,
                           registered_at = '2026-01-02 03:04:05.123456'
                    WHERE order_ref = 'O-1'
                    """);
            return 201;
        });

        Response response = putOrder("O-1", SAMPLE);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body().path("status").asString()).isEqualTo("PAID");
        assertThat(response.body().path("paymentId").asLong()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT registered_at FROM orders", LocalDateTime.class))
                .isEqualTo(LocalDateTime.parse("2026-01-02T03:04:05.123456"));
        assertThat(jdbc.queryForObject("SELECT last_sequence FROM orders", Long.class)).isEqualTo(1);
    }

    private String registrationId(String orderRef) {
        return jdbc.queryForObject("SELECT registration_id FROM orders WHERE order_ref = ?", String.class, orderRef);
    }
}
