package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.PayHooks;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

/** 거래 소유권 검사(설계 6의 O-2~O-6, O-8, O-8a, O-8b, O-8e, O-10). */
@AutoConfigureMockMvc
class PaymentOwnershipTest extends IntegrationTest {

    private static final Caller A = TestCallers.MEMBER;
    private static final Caller B = TestCallers.member(2);
    private static final Caller TERMINAL = TestCallers.terminal("T-01");

    private static final String ORDER_REF = "O-OWN";
    private static final long AMOUNT = 80_000;
    private static final String CARD = "[{\"method\":\"CARD\",\"amount\":80000}]";
    private static final String POINT = "[{\"method\":\"POINT\",\"amount\":80000}]";
    private static final String COMPOSITE =
            "[{\"method\":\"CARD\",\"amount\":60000},{\"method\":\"POINT\",\"amount\":20000}]";
    private static final long MISSING_PAYMENT_ID = 999_999L;
    private static final int WAIT_SECONDS = 10;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    TransactionTemplate transactions;

    @MockitoSpyBean
    PayHooks payHooks;

    /** 응답의 상태 코드와 본문. */
    private record Response(int status, String body) {

        long paymentId() {
            return JsonPath.<Number>read(body, "$.paymentId").longValue();
        }

        String paymentStatus() {
            return JsonPath.read(body, "$.status");
        }

        /** "같은 본문"의 비교 대상. instance는 호출자가 보낸 경로라 넣지 않는다. */
        Problem problem() {
            return new Problem(status, JsonPath.read(body, "$.code"), JsonPath.read(body, "$.title"),
                    JsonPath.read(body, "$.detail"));
        }
    }

    private record Problem(int status, String code, String title, String detail) {
    }

    private Response pay(Caller caller, String key, String orderRef, String channel, String legs, String token)
            throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"" + channel + "\",\"legs\":" + legs
                + ",\"authToken\":\"" + token + "\"}";
        return responseOf(mockMvc.perform(post("/v1/payments").with(TestCallers.as(caller))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse());
    }

    private Response payCard(Caller caller, String key, String orderRef) throws Exception {
        return pay(caller, key, orderRef, "ONLINE", CARD, "mock-approve");
    }

    private Response view(Caller caller, long paymentId) throws Exception {
        return responseOf(mockMvc.perform(get("/v1/payments/" + paymentId).with(TestCallers.as(caller)))
                .andReturn().getResponse());
    }

    private Response cancel(Caller caller, String key, long paymentId) throws Exception {
        return responseOf(mockMvc.perform(post("/v1/payments/" + paymentId + "/cancel")
                .with(TestCallers.as(caller)).header("Idempotency-Key", key)).andReturn().getResponse());
    }

    private static Response responseOf(MockHttpServletResponse response)
            throws Exception {
        return new Response(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static void assertNotFound(Response response, String code) {
        assertThat(response.status()).as(response.body()).isEqualTo(404);
        assertThat(response.problem().code()).isEqualTo(code);
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private String storedStatus(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId);
    }

    private void givePoints(long memberId) {
        testPoints.earn(memberId, 50_000, testTime.now().plus(Duration.ofDays(365)));
    }

    private long balanceOf(long memberId) {
        return PointInvariants.snapshot(jdbcTemplate, memberId).totals().balance();
    }

    /** A의 ONLINE 주문을 만들고 카드로 결제까지 마친다. */
    private long paidByA(String orderRef, String key) throws Exception {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        Response paid = payCard(A, key, orderRef);
        assertThat(paid.status()).as(paid.body()).isEqualTo(201);
        assertThat(paid.paymentStatus()).isEqualTo("PAID");
        return paid.paymentId();
    }

    @Test
    void othersOrderCannotBePaidByCard() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT);

        assertNotFound(payCard(B, "k-1", ORDER_REF), "ORDER_NOT_FOUND");

        assertThat(count("payment")).isZero();
        assertThat(count("idempotency_request")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void othersPointsAreNotTouched() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT);
        testOrders.create("O-OWN-2", Channel.ONLINE, AMOUNT);
        givePoints(1);
        var before = PointInvariants.snapshot(jdbcTemplate, 1);

        assertNotFound(pay(B, "k-1", ORDER_REF, "ONLINE", POINT, "mock-approve"), "ORDER_NOT_FOUND");
        assertNotFound(pay(B, "k-2", "O-OWN-2", "ONLINE", COMPOSITE, "mock-approve"), "ORDER_NOT_FOUND");

        assertThat(PointInvariants.snapshot(jdbcTemplate, 1)).isEqualTo(before);
        assertThat(count("payment")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void othersPaymentLooksMissingOnGet() throws Exception {
        long paymentId = paidByA(ORDER_REF, "k-1");

        Response others = view(B, paymentId);
        Response missing = view(B, MISSING_PAYMENT_ID);

        assertNotFound(others, "PAYMENT_NOT_FOUND");
        assertNotFound(missing, "PAYMENT_NOT_FOUND");
        assertThat(others.problem()).isEqualTo(missing.problem());
        assertThat(view(A, paymentId).status()).isEqualTo(200);
    }

    @Test
    void othersPaymentLooksMissingOnCancel() throws Exception {
        long paymentId = paidByA(ORDER_REF, "k-1");

        Response others = cancel(B, "c-1", paymentId);
        Response missing = cancel(B, "c-2", MISSING_PAYMENT_ID);

        assertNotFound(others, "PAYMENT_NOT_FOUND");
        assertNotFound(missing, "PAYMENT_NOT_FOUND");
        assertThat(others.problem()).isEqualTo(missing.problem());
        assertThat(storedStatus(paymentId)).isEqualTo("PAID");
        assertThat(mockGateway.stats().cancelCalls()).isZero();
    }

    @Test
    void othersKeyDoesNotReplay() throws Exception {
        long paymentId = paidByA(ORDER_REF, "k-1");
        assertThat(cancel(A, "c-1", paymentId).status()).isEqualTo(200);

        Response paid = payCard(B, "k-1", ORDER_REF);
        Response canceled = cancel(B, "c-1", paymentId);

        assertNotFound(paid, "ORDER_NOT_FOUND");
        assertNotFound(canceled, "PAYMENT_NOT_FOUND");
        assertThat(paid.body()).doesNotContain("paymentId");
        assertThat(canceled.body()).doesNotContain("paymentId");
    }

    @Test
    void ownershipPrecedesAmountAndActivePaymentChecks() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 90_000);
        assertNotFound(payCard(B, "k-1", ORDER_REF), "ORDER_NOT_FOUND");

        paidByA("O-OWN-PAID", "k-2");
        assertNotFound(payCard(B, "k-3", "O-OWN-PAID"), "ORDER_NOT_FOUND");

        testOrders.create("O-OWN-FAILED", Channel.ONLINE, AMOUNT);
        Response declined = pay(A, "k-4", "O-OWN-FAILED", "ONLINE", CARD, "mock-decline");
        assertThat(declined.paymentStatus()).isEqualTo("FAILED");
        assertNotFound(cancel(B, "c-1", declined.paymentId()), "PAYMENT_NOT_FOUND");
    }

    @Test
    void createNotFoundBodiesAreIdentical() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT);
        testOrders.create("O-OWN-POS", Channel.POS, 2, AMOUNT);

        Response missing = payCard(B, "k-1", "O-NONE");
        Response others = payCard(B, "k-2", ORDER_REF);
        Response otherChannel = pay(B, "k-3", "O-OWN-POS", "POS", CARD, "mock-approve");

        assertNotFound(missing, "ORDER_NOT_FOUND");
        assertThat(others.problem()).isEqualTo(missing.problem());
        assertThat(otherChannel.problem()).isEqualTo(missing.problem());
        assertThat(count("payment")).isZero();
    }

    @Test
    void foreignOrderDoesNotWaitForLock() throws Exception {
        long orderId = testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT).id();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = executor.submit(() -> transactions.executeWithoutResult(status -> {
                jdbcTemplate.queryForList("SELECT id FROM orders WHERE id = ? FOR UPDATE", orderId);
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            Future<Response> others = executor.submit(() -> payCard(B, "k-1", ORDER_REF));

            assertNotFound(others.get(WAIT_SECONDS, TimeUnit.SECONDS), "ORDER_NOT_FOUND");
            assertThat(holder.isDone()).as("잠금을 놓기 전에 응답해야 한다").isFalse();
            release.countDown();
            holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void foreignCancelDoesNotWaitForLock() throws Exception {
        long paymentId = paidByA(ORDER_REF, "k-1");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = executor.submit(() -> transactions.executeWithoutResult(status -> {
                jdbcTemplate.queryForList("SELECT id FROM payment WHERE id = ? FOR UPDATE", paymentId);
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            Future<Response> others = executor.submit(() -> cancel(B, "c-1", paymentId));

            assertNotFound(others.get(WAIT_SECONDS, TimeUnit.SECONDS), "PAYMENT_NOT_FOUND");
            assertThat(holder.isDone()).as("잠금을 놓기 전에 응답해야 한다").isFalse();
            release.countDown();
            holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(storedStatus(paymentId)).isEqualTo("PAID");
    }

    @Test
    void orderReplacedAfterOwnershipCheckIsNotPaid() throws Exception {
        long orderId = testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT).id();
        testPoints.earn(2, 100_000, testTime.now().plus(Duration.ofDays(365)));
        var before = PointInvariants.snapshot(jdbcTemplate, 2);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // 결제 트랜잭션 밖의 연결에서 주문을 바꿔치기해 바로 커밋한다
            doAnswer(invocation -> {
                executor.submit(() -> {
                    jdbcTemplate.update("DELETE FROM orders WHERE id = ?", orderId);
                    testOrders.create(ORDER_REF, Channel.ONLINE, 2, AMOUNT);
                }).get(WAIT_SECONDS, TimeUnit.SECONDS);
                return null;
            }).when(payHooks).afterOwnershipCheck(anyLong());

            assertNotFound(pay(A, "k-1", ORDER_REF, "ONLINE", POINT, "mock-approve"), "ORDER_NOT_FOUND");
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        verify(payHooks).afterOwnershipCheck(orderId);
        assertThat(count("payment")).isZero();
        assertThat(PointInvariants.snapshot(jdbcTemplate, 2)).isEqualTo(before);
    }

    @Test
    void everyPaymentResponseIsNotStored() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, AMOUNT);

        MockHttpServletResponse created = mockMvc.perform(post("/v1/payments").with(TestCallers.as(A))
                .header("Idempotency-Key", "k-1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"orderRef\":\"" + ORDER_REF + "\",\"channel\":\"ONLINE\",\"legs\":" + CARD
                        + ",\"authToken\":\"mock-approve\"}")).andReturn().getResponse();
        assertNotStored(created, 201);
        long paymentId = responseOf(created).paymentId();
        String path = "/v1/payments/" + paymentId;

        assertNotStored(mockMvc.perform(get(path).with(TestCallers.as(A))).andReturn().getResponse(), 200);
        assertNotStored(mockMvc.perform(get(path).with(TestCallers.as(B))).andReturn().getResponse(), 404);
        assertNotStored(mockMvc.perform(get(path)).andReturn().getResponse(), 401);
        assertNotStored(mockMvc.perform(post(path + "/cancel").with(TestCallers.as(A))
                .header("Idempotency-Key", "c-1")).andReturn().getResponse(), 200);
    }

    private static void assertNotStored(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getHeaders("Cache-Control")).as("status %d", status).containsExactly("no-store");
    }

    @Test
    void terminalHandlesPosOnly() throws Exception {
        testOrders.create("O-OWN-UNPAID", Channel.ONLINE, AMOUNT);
        long paymentId = paidByA(ORDER_REF, "k-1");

        assertNotFound(pay(TERMINAL, "k-2", "O-OWN-UNPAID", "ONLINE", CARD, "mock-approve"), "ORDER_NOT_FOUND");
        assertNotFound(view(TERMINAL, paymentId), "PAYMENT_NOT_FOUND");
        assertNotFound(cancel(TERMINAL, "c-1", paymentId), "PAYMENT_NOT_FOUND");
        assertThat(storedStatus(paymentId)).isEqualTo("PAID");
    }

    @Test
    void memberCannotHandleOwnPosPayments() throws Exception {
        testOrders.create(ORDER_REF, Channel.POS, AMOUNT);
        testOrders.create("O-OWN-POS-2", Channel.POS, AMOUNT);
        Response paid = pay(TERMINAL, "k-1", ORDER_REF, "POS", CARD, "mock-approve");
        assertThat(paid.status()).as(paid.body()).isEqualTo(201);

        assertNotFound(view(A, paid.paymentId()), "PAYMENT_NOT_FOUND");
        assertNotFound(cancel(A, "c-1", paid.paymentId()), "PAYMENT_NOT_FOUND");
        assertNotFound(pay(A, "k-2", "O-OWN-POS-2", "POS", CARD, "mock-approve"), "ORDER_NOT_FOUND");
        assertThat(storedStatus(paid.paymentId())).isEqualTo("PAID");
        assertThat(count("payment")).isEqualTo(1);
    }

    @Test
    void terminalPaysPosOrderWithMembersPoints() throws Exception {
        givePoints(1);
        testOrders.create(ORDER_REF, Channel.POS, 100_000);

        Response paid = pay(TERMINAL, "k-1", ORDER_REF, "POS",
                "[{\"method\":\"CARD\",\"amount\":80000},{\"method\":\"POINT\",\"amount\":20000}]", "mock-approve");

        assertThat(paid.status()).as(paid.body()).isEqualTo(201);
        assertThat(paid.paymentStatus()).isEqualTo("PAID");
        assertThat(balanceOf(1)).isEqualTo(30_000);

        Response canceled = cancel(TestCallers.terminal("T-02"), "c-1", paid.paymentId());

        assertThat(canceled.status()).as(canceled.body()).isEqualTo(200);
        assertThat(balanceOf(1)).isEqualTo(50_000);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
