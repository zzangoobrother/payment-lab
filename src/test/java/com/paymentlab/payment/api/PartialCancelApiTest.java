package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.payment.application.CancelHooks;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 품목 취소 API의 본문, 오류 코드, 응답 형식(설계 5.3, 5.8). */
@AutoConfigureMockMvc
class PartialCancelApiTest extends PartialCancelScenarios {

    private static final long WAIT_SECONDS = 20;
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @MockitoSpyBean
    CancelHooks hooks;
    @MockitoSpyBean
    CancelPreparation preparationSpy;

    private record Reply(int status, JsonNode json) {

        String code() {
            return json.get("code").stringValue();
        }
    }

    private Reply perform(MockHttpServletRequestBuilder request) throws Exception {
        var response = mockMvc.perform(request.with(TestCallers.as(TestCallers.MEMBER))).andReturn().getResponse();
        return new Reply(response.getStatus(),
                jsonMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
    }

    private MockHttpServletRequestBuilder cancelRequest(long paymentId, String key) {
        return MockMvcRequestBuilders.post("/v1/payments/" + paymentId + "/cancel").header("Idempotency-Key", key);
    }

    /** 본문을 그대로 보낸다. null이면 본문이 없다. */
    private Reply cancel(long paymentId, String key, String body) throws Exception {
        MockHttpServletRequestBuilder request = cancelRequest(paymentId, key);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return perform(request);
    }

    private static String items(String... itemRefs) {
        return List.of(itemRefs).stream().map(ref -> "\"" + ref + "\"")
                .collect(Collectors.joining(",", "{\"itemRefs\":[", "]}"));
    }

    private Reply get(long paymentId) throws Exception {
        return perform(MockMvcRequestBuilders.get("/v1/payments/" + paymentId));
    }

    private void fault(long paymentId, String action) {
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), action, OVER_READ_TIMEOUT_MILLIS);
    }

    /** 시작 전 거절: 코드와 상태를 확인하고 멱등 행이 늘지 않았음을 본다. */
    private void assertRefused(long paymentId, String key, String body, int status, String code) throws Exception {
        long rows = cancelIdempotencyRows();
        long cancels = count("SELECT COUNT(*) FROM payment_cancel");

        Reply reply = cancel(paymentId, key, body);

        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.code()).isEqualTo(code);
        assertThat(reply.json().toString()).doesNotContain("39000").doesNotContain("26000");
        assertThat(cancelIdempotencyRows()).isEqualTo(rows);
        assertThat(count("SELECT COUNT(*) FROM payment_cancel")).isEqualTo(cancels);
    }

    /** C-14: 5.3 표의 1~5행. */
    @Test
    void refusalsBeforeStartLeaveNoIdempotencyRow() throws Exception {
        long paymentId = paidExample("O-8101");
        testOrders.create("O-8102", com.paymentlab.shared.Channel.ONLINE, AMOUNT);
        long plain = paymentService.pay(command("PAY-O-8102", "O-8102", AMOUNT, "mock-approve")).view().paymentId();
        long free = paidItems("O-8103", 0, 0, item("A", 10_000, 0), item("GIFT", 1_000, 1_000));

        jdbcTemplate.update("UPDATE payment SET status = 'UNKNOWN' WHERE id = ?", paymentId);
        assertRefused(paymentId, "k", items("B"), 409, "PAYMENT_NOT_CANCELABLE");
        jdbcTemplate.update("UPDATE payment SET status = 'PAID' WHERE id = ?", paymentId);

        assertRefused(plain, "k", items("B"), 409, "PARTIAL_CANCEL_NOT_SUPPORTED");
        assertRefused(paymentId, "k", items("C"), 422, "UNKNOWN_ITEM");
        // 대소문자만 다른 품목은 다른 품목이다
        assertRefused(paymentId, "k", items("b"), 422, "UNKNOWN_ITEM");
        assertRefused(free, "k", items("GIFT"), 422, "NOTHING_TO_CANCEL");

        // 거절된 키는 같은 요청이 아니어도 다시 쓸 수 있다
        assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(200);
    }

    /** C-14: 5.3 표의 2, 6~9행. */
    @Test
    void rowsAfterStartFollowTheDecisionTable() throws Exception {
        long paymentId = paidItems("O-8104", 0, 30_000, item("A", 30_000, 0), item("B", 30_000, 0),
                item("C", 30_000, 0));
        fault(paymentId, "DELAY_AFTER_SAVE");

        assertThat(cancel(paymentId, "first", items("A")).status()).isEqualTo(202);
        // 6행: 같은 품목이 진행 중이면 새 취소 없이 그 결과
        Reply observed = cancel(paymentId, "observe", items("A"));
        assertThat(observed.status()).isEqualTo(202);
        assertThat(observed.json().get("status").stringValue()).isEqualTo("CANCELING");
        assertThat(observed.json().get("canceledAmount").longValue()).isZero();
        assertThat(observed.json().get("items")).hasSize(3);
        // 7행
        assertRefused(paymentId, "k", items("B"), 409, "CANCEL_IN_PROGRESS");
        assertRefused(paymentId, "k", items("A", "B"), 409, "CANCEL_IN_PROGRESS");
        assertRefused(paymentId, "k", null, 409, "CANCEL_IN_PROGRESS");

        testTime.advance(Duration.ofSeconds(11));
        recoveryWorker.runOnce("worker-api");

        // 6행: 완료된 같은 품목
        assertThat(cancel(paymentId, "done", items("A")).status()).isEqualTo(200);
        // 8행
        assertRefused(paymentId, "k", items("A", "B"), 409, "ITEM_ALREADY_CANCELED");
        // 9행
        assertThat(cancel(paymentId, "rest", items("C", "B")).status()).isEqualTo(200);
        // 2행
        assertThat(cancel(paymentId, "all", null).status()).isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM payment_cancel")).isEqualTo(2);
        assertThat(cancelIdempotencyRows()).isEqualTo(5);
    }

    @Autowired
    com.paymentlab.recovery.application.RecoveryWorker recoveryWorker;

    /** 시작한 뒤 결제사가 거절하면 422가 나가도 멱등 행이 남고 재전송도 422다. */
    @Test
    void rejectionAfterStartKeepsTheIdempotencyRow() throws Exception {
        long paymentId = paidExample("O-8105");
        fault(paymentId, "REJECT");

        Reply reply = cancel(paymentId, "k", items("B"));

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("CANCEL_REJECTED");
        assertThat(cancelIdempotencyRows()).isEqualTo(1);
        assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(422);
        assertRefused(paymentId, "k", items("A"), 409, "IDEMPOTENCY_KEY_REUSED");
        assertRefused(paymentId, "k", null, 409, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void openCircuitRefusesWithoutIdempotencyRow() throws Exception {
        long paymentId = paidExample("O-8106");
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        assertRefused(paymentId, "k", items("B"), 503, "PROVIDER_UNAVAILABLE");
    }

    /** 멱등 조회를 지난 첫 요청을 멈춘 채 meanwhile을 실행하고, 풀어 준 뒤의 응답을 돌려준다. */
    private Reply pausedAfterMiss(long paymentId, String key, String body, Action meanwhile) throws Exception {
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                paused.countDown();
                if (!resume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재개 대기 시간 초과");
                }
            }
            return null;
        }).when(hooks).afterIdempotencyMiss(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Reply> waiting = executor.submit(() -> cancel(paymentId, key, body));
            assertThat(paused.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            meanwhile.run();
            resume.countDown();
            return waiting.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            resume.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    /** 잠금을 기다리는 사이 같은 키가 끝났고 판정은 거절(8행)인 경우: 오류가 아니라 재생이다. */
    @Test
    void sameKeyFinishedWhileWaitingIsReplayedInsteadOfRefused() throws Exception {
        long paymentId = paidExample("O-8107");

        Reply reply = pausedAfterMiss(paymentId, "k", items("B"), () -> {
            fault(paymentId, "REJECT");
            assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(422);
            assertThat(cancel(paymentId, "other", null).status()).isEqualTo(200);
        });

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("CANCEL_REJECTED");
        verify(preparationSpy, never()).findExisting(any());
    }

    /** 같은 상황의 7행. */
    @Test
    void sameKeyFinishedWhileWaitingIsReplayedInsteadOfCancelInProgress() throws Exception {
        long paymentId = paidExample("O-8108");

        Reply reply = pausedAfterMiss(paymentId, "k", items("B"), () -> {
            fault(paymentId, "REJECT");
            assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(422);
            fault(paymentId, "DELAY_AFTER_SAVE");
            assertThat(cancel(paymentId, "other", items("A")).status()).isEqualTo(202);
        });

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("CANCEL_REJECTED");
    }

    /** 멱등 유일 제약이 실제로 충돌해 findExisting으로 가는 경우: 같은 품목이면 재생이다. */
    @Test
    void uniqueKeyCollisionWithSameItemsReplays() throws Exception {
        long paymentId = paidExample("O-8109");

        Reply reply = pausedAfterMiss(paymentId, "k", items("B"),
                () -> assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(200));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(cancelIdempotencyRows()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        verify(preparationSpy, times(1)).findExisting(any());
    }

    /** 다른 품목이면 IDEMPOTENCY_KEY_REUSED이고, 롤백된 시도는 남지 않는다. */
    @Test
    void uniqueKeyCollisionWithOtherItemsIsKeyReuse() throws Exception {
        long paymentId = paidExample("O-8110");

        Reply reply = pausedAfterMiss(paymentId, "k", items("A"),
                () -> assertThat(cancel(paymentId, "k", items("B")).status()).isEqualTo(200));

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:26000:8000");
        assertThat(cancelAttemptAmounts(paymentId)).containsExactly(26_000L);
        verify(preparationSpy, times(1)).findExisting(any());
    }

    private static List<String> malformedBodies() {
        String tooMany = IntStream.range(0, 101).mapToObj(i -> "\"i" + i + "\"")
                .collect(Collectors.joining(",", "{\"itemRefs\":[", "]}"));
        return new ArrayList<>(List.of("null", "{}", "{\"itemRefs\":null}", "{\"itemRefs\":[]}",
                "{\"items\":[\"B\"]}", "{\"itemRefs\":[\"B\"],\"all\":true}", items("B", "B"), tooMany,
                items("x".repeat(65)), items(" "), items(""), "{\"itemRefs\":[null]}", "{\"itemRefs\":[1]}",
                "{\"itemRefs\":\"B\"}", "{\"itemRefs\":[\"B\"],\"itemRefs\":[\"A\"]}", items("B") + "x", "[]",
                "\"B\"", "{", " ", "\n", "{\"itemRefs\":[\"B\"]" + " ".repeat(200_000) + "}"));
    }

    @Test
    void malformedBodiesAre400AndChangeNothing() throws Exception {
        long paymentId = paidExample("O-8111");

        for (String body : malformedBodies()) {
            assertRefused(paymentId, "k", body, 400, "INVALID_REQUEST");
        }
        // JSON이 아닌 본문 형식
        for (String body : List.of(items("B"), "&&&")) {
            Reply form = perform(cancelRequest(paymentId, "k")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).content(body));
            assertThat(form.status()).as(body).isEqualTo(400);
        }

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelAttemptAmounts(paymentId)).isEmpty();
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(cancelIdempotencyRows()).isZero();
    }

    /** 짝이 없는 서로게이트는 본문 오류이고, 짝이 맞는 보충 문자는 품목 판정까지 간다. */
    @Test
    void unpairedSurrogateItemRefIs400() throws Exception {
        long paymentId = paidExample("O-8117");

        assertRefused(paymentId, "k", items("\\uD800"), 400, "INVALID_REQUEST");
        assertRefused(paymentId, "k", items("\\uD83D\\uDE00"), 422, "UNKNOWN_ITEM");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelAttemptAmounts(paymentId)).isEmpty();
        assertThat(cancelIdempotencyRows()).isZero();
    }

    @Test
    void boundarySizesAreAccepted() throws Exception {
        long paymentId = paidExample("O-8112");
        String hundred = IntStream.range(0, 100).mapToObj(i -> "\"i" + i + "\"")
                .collect(Collectors.joining(",", "{\"itemRefs\":[", "]}"));

        // 형식은 통과해 품목 판정까지 간다
        assertRefused(paymentId, "k", hundred, 422, "UNKNOWN_ITEM");
        assertRefused(paymentId, "k", items("x".repeat(64)), 422, "UNKNOWN_ITEM");
    }

    @Test
    void zeroByteBodyCancelsEverything() throws Exception {
        long paymentId = paidExample("O-8113");

        Reply reply = cancel(paymentId, "k", "");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.json().get("status").stringValue()).isEqualTo("CANCELED");
        assertThat(reply.json().get("canceledAmount").longValue()).isEqualTo(85_000);
    }

    @Test
    void responseAndGetShowCanceledAmountsAndItems() throws Exception {
        long paymentId = paidExample("O-8114");
        Reply canceled = cancel(paymentId, "k", items("B"));

        assertThat(canceled.status()).isEqualTo(200);
        for (JsonNode json : List.of(canceled.json(), get(paymentId).json())) {
            assertThat(json.get("status").stringValue()).isEqualTo("PAID");
            assertThat(json.get("amount").longValue()).isEqualTo(85_000);
            assertThat(json.get("canceledAmount").longValue()).isEqualTo(34_000);
            assertThat(json.get("legs").get(0).get("canceledAmount").longValue()).isEqualTo(26_000);
            assertThat(json.get("legs").get(1).get("canceledAmount").longValue()).isEqualTo(8_000);
            assertThat(json.get("items").toString()).isEqualTo(
                    "[{\"itemRef\":\"A\",\"cardAmount\":39000,\"pointAmount\":12000,\"canceled\":false},"
                            + "{\"itemRef\":\"B\",\"cardAmount\":26000,\"pointAmount\":8000,\"canceled\":true}]");
        }
    }

    @Test
    void paymentWithoutQuoteHasNoItemsField() throws Exception {
        testOrders.create("O-8115", com.paymentlab.shared.Channel.ONLINE, AMOUNT);
        long paymentId = paymentService.pay(command("PAY-O-8115", "O-8115", AMOUNT, "mock-approve"))
                .view().paymentId();

        assertThat(get(paymentId).json().has("items")).isFalse();
        assertThat(get(paymentId).json().get("canceledAmount").longValue()).isZero();

        Reply canceled = cancel(paymentId, "k", null);

        assertThat(canceled.json().has("items")).isFalse();
        assertThat(canceled.json().get("canceledAmount").longValue()).isEqualTo(AMOUNT);
    }

    @Test
    void partiallyCanceledOrderRejectsNewPayment() throws Exception {
        long paymentId = paidExample("O-8116");
        cancel(paymentId, "k", items("B"));

        String body = "{\"orderRef\":\"O-8116\",\"channel\":\"ONLINE\",\"legs\":[{\"method\":\"CARD\","
                + "\"amount\":85000}],\"authToken\":\"mock-approve\"}";
        Reply reply = perform(MockMvcRequestBuilders.post("/v1/payments").header("Idempotency-Key", "again")
                .contentType(MediaType.APPLICATION_JSON).content(body));

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("ORDER_ALREADY_HAS_ACTIVE_PAYMENT");
    }
}
