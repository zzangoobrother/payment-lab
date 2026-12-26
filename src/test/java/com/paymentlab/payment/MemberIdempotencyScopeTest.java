package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.CancelHooks;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/** 멱등 키의 범위가 호출자별로 나뉘는지 검증한다(설계 6의 O-7, O-8c, O-13). */
@AutoConfigureMockMvc
class MemberIdempotencyScopeTest extends IntegrationTest {

    private static final Caller A = TestCallers.MEMBER;
    private static final Caller B = TestCallers.member(2);
    private static final Caller TERMINAL = TestCallers.terminal("T-01");

    private static final long AMOUNT = 80_000;
    private static final int WAIT_SECONDS = 10;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    DataSource dataSource;

    @MockitoSpyBean
    CancelHooks cancelHooks;

    /** 응답의 상태 코드와 본문. */
    private record Response(int status, String body) {

        long paymentId() {
            return JsonPath.<Number>read(body, "$.paymentId").longValue();
        }

        String paymentStatus() {
            return JsonPath.read(body, "$.status");
        }

        String code() {
            return JsonPath.read(body, "$.code");
        }
    }

    /** 멱등 행의 범위와 가리키는 결제. */
    private record ScopeRow(String scope, long paymentId) {
    }

    @FunctionalInterface
    private interface Request {
        Response send() throws Exception;
    }

    private Response pay(Caller caller, String key, String orderRef, String channel, String token) throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"" + channel
                + "\",\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"" + token + "\"}";
        return responseOf(mockMvc.perform(post("/v1/payments").with(TestCallers.as(caller))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse());
    }

    private Response payOnline(Caller caller, String key, String orderRef) throws Exception {
        return pay(caller, key, orderRef, "ONLINE", "mock-approve");
    }

    private Response cancel(Caller caller, String key, long paymentId) throws Exception {
        return responseOf(mockMvc.perform(post("/v1/payments/" + paymentId + "/cancel")
                .with(TestCallers.as(caller)).header("Idempotency-Key", key)).andReturn().getResponse());
    }

    private static Response responseOf(MockHttpServletResponse response) throws Exception {
        return new Response(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    /** 두 요청을 각자의 스레드에서, 둘 다 준비된 뒤 래치로 동시에 출발시킨다. */
    private List<Response> together(Request first, Request second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Response>> futures = List.of(first, second).stream()
                    .map(request -> executor.submit(() -> {
                        ready.countDown();
                        await(start);
                        return request.send();
                    }))
                    .toList();
            await(ready);
            start.countDown();
            return List.of(futures.get(0).get(WAIT_SECONDS, TimeUnit.SECONDS),
                    futures.get(1).get(WAIT_SECONDS, TimeUnit.SECONDS));
        } finally {
            start.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("래치 대기 시간 초과");
        }
    }

    private long paymentCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment", Long.class);
    }

    private List<ScopeRow> scopeRows(String operation) {
        return jdbcTemplate.query("""
                        SELECT client_scope, payment_id FROM idempotency_request WHERE operation = ?
                        ORDER BY client_scope""",
                (rs, rowNum) -> new ScopeRow(rs.getString(1), rs.getLong(2)), operation);
    }

    private static void assertCreatedAndPaid(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        assertThat(response.paymentStatus()).isEqualTo("PAID");
    }

    private static void assertCanceled(Response response, long paymentId) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        assertThat(response.paymentStatus()).isEqualTo("CANCELED");
        assertThat(response.paymentId()).isEqualTo(paymentId);
    }

    private long memberOf(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT member_id FROM payment WHERE id = ?", Long.class, paymentId);
    }

    @Test
    void twoMembersPayWithSameKey() throws Exception {
        testOrders.create("O-MS-1", Channel.ONLINE, 1, AMOUNT);
        testOrders.create("O-MS-2", Channel.ONLINE, 2, AMOUNT);

        List<Response> paid = together(() -> payOnline(A, "K-1", "O-MS-1"), () -> payOnline(B, "K-1", "O-MS-2"));

        paid.forEach(MemberIdempotencyScopeTest::assertCreatedAndPaid);
        assertThat(memberOf(paid.get(0).paymentId())).isEqualTo(1);
        assertThat(memberOf(paid.get(1).paymentId())).isEqualTo(2);
        assertThat(paymentCount()).isEqualTo(2);
        assertThat(scopeRows("CREATE_PAYMENT")).containsExactly(
                new ScopeRow("ONLINE:1", paid.get(0).paymentId()),
                new ScopeRow("ONLINE:2", paid.get(1).paymentId()));
    }

    @Test
    void twoMembersCancelWithSameKey() throws Exception {
        testOrders.create("O-MS-1", Channel.ONLINE, 1, AMOUNT);
        testOrders.create("O-MS-2", Channel.ONLINE, 2, AMOUNT);
        long first = payOnline(A, "K-A", "O-MS-1").paymentId();
        long second = payOnline(B, "K-B", "O-MS-2").paymentId();
        // 두 취소가 모두 멱등 행이 없음을 확인한 뒤에야 잠금으로 나아가게 해 처리 구간을 겹친다
        CountDownLatch bothMissed = new CountDownLatch(2);
        doAnswer(invocation -> {
            bothMissed.countDown();
            await(bothMissed);
            return null;
        }).when(cancelHooks).afterIdempotencyMiss(anyLong());

        List<Response> canceled = together(() -> cancel(A, "C-1", first), () -> cancel(B, "C-1", second));
        List<Response> replayed = together(() -> cancel(A, "C-1", first), () -> cancel(B, "C-1", second));

        assertCanceled(canceled.get(0), first);
        assertCanceled(canceled.get(1), second);
        assertCanceled(replayed.get(0), first);
        assertCanceled(replayed.get(1), second);
        assertThat(scopeRows("CANCEL_PAYMENT")).containsExactly(
                new ScopeRow("ONLINE:1", first), new ScopeRow("ONLINE:2", second));
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(2);
    }

    @Test
    void memberAndTerminalWithSameKeyDoNotCollide() throws Exception {
        testOrders.create("O-MS-1", Channel.ONLINE, 1, AMOUNT);
        testOrders.create("O-MS-POS", Channel.POS, 1, AMOUNT);

        Response online = payOnline(A, "K-1", "O-MS-1");
        Response pos = pay(TERMINAL, "K-1", "O-MS-POS", "POS", "mock-approve");

        assertCreatedAndPaid(online);
        assertCreatedAndPaid(pos);
        assertThat(scopeRows("CREATE_PAYMENT")).containsExactly(
                new ScopeRow("ONLINE:1", online.paymentId()), new ScopeRow("POS", pos.paymentId()));
    }

    @Test
    void sameMemberReusingKeyForOtherOrderIsRejected() throws Exception {
        testOrders.create("O-MS-1", Channel.ONLINE, 1, AMOUNT);
        testOrders.create("O-MS-2", Channel.ONLINE, 1, AMOUNT);
        assertCreatedAndPaid(payOnline(A, "K-1", "O-MS-1"));

        Response reused = payOnline(A, "K-1", "O-MS-2");

        assertThat(reused.status()).as(reused.body()).isEqualTo(409);
        assertThat(reused.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(paymentCount()).isEqualTo(1);
    }

    /** V13 전의 범위 'ONLINE'으로 남은 행을 V13의 SQL이 옮기면, 옛 키의 재요청이 기존 결제를 재생한다. */
    @Test
    void migratedRowsAreReplayed() throws Exception {
        testOrders.create("O-MS-F", Channel.ONLINE, 1, AMOUNT);
        testOrders.create("O-MS-P", Channel.ONLINE, 1, AMOUNT);
        Response failed = pay(A, "K-F", "O-MS-F", "ONLINE", "mock-decline");
        assertThat(failed.paymentStatus()).isEqualTo("FAILED");
        Response paid = payOnline(A, "K-P", "O-MS-P");
        assertCreatedAndPaid(paid);
        assertCanceled(cancel(A, "C-P", paid.paymentId()), paid.paymentId());
        assertThat(jdbcTemplate.update("UPDATE idempotency_request SET client_scope = 'ONLINE'")).isEqualTo(3);
        long payments = paymentCount();
        var calls = mockGateway.stats();

        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V13__idempotency_member_scope.sql"))
                .execute(dataSource);
        Response failedAgain = pay(A, "K-F", "O-MS-F", "ONLINE", "mock-decline");
        Response paidAgain = payOnline(A, "K-P", "O-MS-P");
        Response canceledAgain = cancel(A, "C-P", paid.paymentId());

        assertThat(failedAgain.status()).as(failedAgain.body()).isEqualTo(200);
        assertThat(failedAgain.paymentId()).isEqualTo(failed.paymentId());
        assertThat(paidAgain.status()).as(paidAgain.body()).isEqualTo(200);
        assertThat(paidAgain.paymentId()).isEqualTo(paid.paymentId());
        assertCanceled(canceledAgain, paid.paymentId());
        // 옮기지 못한 취소 행은 같은 200을 돌려주며 새 행을 남기므로, 행 수와 범위로 재생임을 확인한다
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_request", Long.class))
                .isEqualTo(3);
        assertThat(scopeRows("CANCEL_PAYMENT"))
                .containsExactly(new ScopeRow("ONLINE:1", paid.paymentId()));
        assertThat(paymentCount()).isEqualTo(payments);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(calls.authorizeCalls());
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(calls.cancelCalls());
    }
}
