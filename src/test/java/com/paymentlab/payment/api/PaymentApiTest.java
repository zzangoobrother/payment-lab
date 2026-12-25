package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PaymentApiTest extends IntegrationTest {

    private static final String ORDER_REF = "O-2001";
    private static final String CARD_80000 = "{\"method\":\"CARD\",\"amount\":80000}";

    @Autowired
    MockMvc mockMvc;

    @MockitoSpyBean
    PaymentCompletion completion;
    @MockitoSpyBean
    PaymentGateway gateway;

    private static String body(String orderRef, String channel, String legs, String token) {
        return "{\"orderRef\":\"" + orderRef + "\",\"channel\":" + channel + ",\"legs\":" + legs
                + ",\"authToken\":\"" + token + "\"}";
    }

    private static String cardBody(String token) {
        return body(ORDER_REF, "\"ONLINE\"", "[" + CARD_80000 + "]", token);
    }

    private ResultActions pay(String key, String json) throws Exception {
        MockHttpServletRequestBuilder request = post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .contentType(MediaType.APPLICATION_JSON).content(json);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request);
    }

    private long paymentCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment", Long.class);
    }

    private long idOf(ResultActions result) throws Exception {
        String content = result.andReturn().getResponse().getContentAsString();
        return Long.parseLong(content.replaceAll(".*\"paymentId\":(\\d+).*", "$1"));
    }

    @Test
    void approvedPaymentReturns201() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", cardBody("mock-approve")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.amount").value(80000))
                .andExpect(jsonPath("$.legs[0].amount").value(80000))
                .andExpect(jsonPath("$.legs[0].method").value("CARD"))
                .andExpect(jsonPath("$.legs[0].status").value("APPROVED"));
    }

    @Test
    void declinedPaymentReturns201WithFailed() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", cardBody("mock-decline")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void unknownPaymentReturns202() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", cardBody("mock-delay-3000")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("UNKNOWN"));
    }

    @Test
    void replayOfFinalPaymentReturns200() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        long first = idOf(pay("k-1", cardBody("mock-approve")).andExpect(status().isCreated()));
        pay("k-1", cardBody("mock-approve")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(first));
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void replayOfUnknownPaymentReturns202() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", cardBody("mock-delay-3000")).andExpect(status().isAccepted());
        pay("k-1", cardBody("mock-delay-3000")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("UNKNOWN"));
    }

    @Test
    void reusedKeyWithDifferentBodyReturns409() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        testOrders.create("O-2002", Channel.ONLINE, 80000);

        pay("k-1", cardBody("mock-approve")).andExpect(status().isCreated());
        pay("k-1", body("O-2002", "\"ONLINE\"", "[" + CARD_80000 + "]", "mock-approve"))
                .andExpect(problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void missingIdempotencyKeyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay(null, cardBody("mock-approve")).andExpect(problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED"));
        pay("  ", cardBody("mock-approve")).andExpect(problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED"));
    }

    @Test
    void tooLongIdempotencyKeyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k".repeat(101), cardBody("mock-approve")).andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        assertThat(paymentCount()).isZero();
    }

    @Test
    void masksTokenOnInvalidRequest(CapturedOutput output) throws Exception {
        String secret = "SECRET-TOKEN-9f3a";
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        // 잘못된 enum 요청과 음수 금액 요청 모두 토큰이 응답·로그에 새지 않아야 한다
        MvcResult badEnum = pay("k-1", body(ORDER_REF, "\"WEB\"", "[" + CARD_80000 + "]", secret))
                .andExpect(status().isBadRequest()).andReturn();
        MvcResult badAmount = pay("k-2", body(ORDER_REF, "\"ONLINE\"",
                "[{\"method\":\"CARD\",\"amount\":-1}]", secret))
                .andExpect(status().isBadRequest()).andReturn();

        assertThat(badEnum.getResponse().getContentAsString()).doesNotContain(secret).doesNotContain("WEB");
        assertThat(badAmount.getResponse().getContentAsString()).doesNotContain(secret).doesNotContain("-1");
        assertThat(output.getAll()).doesNotContain(secret);

        PaymentRequest request = new PaymentRequest(ORDER_REF, Channel.ONLINE,
                List.of(new LegRequest(PaymentMethod.CARD, 80000)), secret, null);
        assertThat(request.toString()).doesNotContain(secret);
        assertThat(request.legs().getFirst().toString()).doesNotContain(secret);
    }

    @Test
    void invalidLegsCreateNothing() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        String card = "{\"method\":\"CARD\",\"amount\":40000}";
        String point = "{\"method\":\"POINT\",\"amount\":40000}";

        List<String> invalidLegs = List.of(
                "[null]",
                "[" + card + "," + card + "]",
                "[" + point + "," + point + "]",
                "[{\"method\":\"CARD\",\"amount\":0}]");

        int i = 0;
        for (String legs : invalidLegs) {
            pay("k-" + i++, body(ORDER_REF, "\"ONLINE\"", legs, "mock-approve"))
                    .andExpect(status().isBadRequest());
        }
        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    /** authToken 필드 자체를 뺀 요청 본문. */
    private static String bodyWithoutToken(String orderRef, String legs) {
        return "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":" + legs + "}";
    }

    private static String leg(String method, long amount) {
        return "{\"method\":\"" + method + "\",\"amount\":" + amount + "}";
    }

    private void earnPoints(long amount) {
        testPoints.earn(1L, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    @Test
    void authTokenRequiredOnlyWithCardLeg() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        testOrders.create("O-2002", Channel.ONLINE, 8000);
        testOrders.create("O-2003", Channel.ONLINE, 8000);
        earnPoints(30000);

        String composite = "[" + leg("CARD", 60000) + "," + leg("POINT", 20000) + "]";
        for (String legs : List.of("[" + CARD_80000 + "]", composite)) {
            assertRejected(bodyWithoutToken(ORDER_REF, legs));
            assertRejected(bodyWithoutToken(ORDER_REF, legs).replace("}]}", "}],\"authToken\":null}"));
            assertRejected(body(ORDER_REF, "\"ONLINE\"", legs, ""));
            assertRejected(body(ORDER_REF, "\"ONLINE\"", legs, "  "));
        }

        // 포인트 단독은 생략할 수 있고, 보내도 무시한다
        pay("k-p1", bodyWithoutToken("O-2002", "[" + leg("POINT", 8000) + "]"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.legs[0].method").value("POINT"))
                .andExpect(jsonPath("$.legs[0].status").value("APPROVED"));
        pay("k-p1", bodyWithoutToken("O-2002", "[" + leg("POINT", 8000) + "]"))
                .andExpect(status().isOk());
        pay("k-p2", body("O-2003", "\"ONLINE\"", "[" + leg("POINT", 8000) + "]", "ignored"))
                .andExpect(status().isCreated());
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void missingTokenWinsOverMissingIdempotencyKeyOnlyWithCardLeg() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        testOrders.create("O-2002", Channel.ONLINE, 8000);
        earnPoints(30000);
        String composite = "[" + leg("CARD", 60000) + "," + leg("POINT", 20000) + "]";

        for (String legs : List.of("[" + CARD_80000 + "]", composite)) {
            for (String json : List.of(bodyWithoutToken(ORDER_REF, legs),
                    body(ORDER_REF, "\"ONLINE\"", legs, "  "))) {
                for (String key : new String[] {null, "  "}) {
                    pay(key, json).andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
                }
            }
        }
        assertThat(paymentCount()).isZero();

        String pointOnly = bodyWithoutToken("O-2002", "[" + leg("POINT", 8000) + "]");
        pay(null, pointOnly).andExpect(problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED"));
        pay("k-1", pointOnly).andExpect(status().isCreated());
    }

    @Test
    void insufficientPointsReturns422() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", bodyWithoutToken(ORDER_REF, "[" + leg("POINT", 80000) + "]"))
                .andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_POINTS"))
                .andExpect(jsonPath("$.detail").value("사용 가능한 포인트가 부족합니다"));
        assertThat(paymentCount()).isZero();
    }

    @Test
    void legOrderDoesNotMatter() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        testOrders.create("O-2002", Channel.ONLINE, 80000);
        earnPoints(40000);
        doReturn(new GatewayResult.Unknown("test")).when(gateway).authorize(any());
        String cardFirst = "[" + leg("CARD", 60000) + "," + leg("POINT", 20000) + "]";
        String pointFirst = "[" + leg("POINT", 20000) + "," + leg("CARD", 60000) + "]";

        long first = idOf(pay("k-1", body(ORDER_REF, "\"ONLINE\"", cardFirst, "t"))
                .andExpect(status().isAccepted()));
        long second = idOf(pay("k-2", body("O-2002", "\"ONLINE\"", pointFirst, "t"))
                .andExpect(status().isAccepted()));
        // 멱등 해시는 Leg 순서와 무관하다
        pay("k-2", body("O-2002", "\"ONLINE\"", cardFirst, "t")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.paymentId").value(second));

        for (long id : List.of(first, second)) {
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM point_reservation r JOIN payment_leg l ON l.id = r.leg_id
                    WHERE l.payment_id = ? AND l.method = 'POINT' AND r.status = 'HELD'""", Long.class, id))
                    .isEqualTo(1);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM point_reservation", Long.class))
                .isEqualTo(2);
    }

    @Test
    void unsupportedLegCombinationsAre400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        earnPoints(80000);

        int i = 0;
        for (String method : List.of("POINT", "CARD")) {
            String legs = "[" + leg(method, 40000) + "," + leg(method, 40000) + "]";
            pay("k-" + i++, body(ORDER_REF, "\"ONLINE\"", legs, "mock-approve"))
                    .andExpect(problem(HttpStatus.BAD_REQUEST, "UNSUPPORTED_PAYMENT_METHOD"));
        }
        assertThat(paymentCount()).isZero();
    }

    @Test
    void compositeAmountProblemsReturn422() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        earnPoints(80000);

        for (String legs : List.of(
                "[" + leg("CARD", 60000) + "," + leg("POINT", 10000) + "]",
                "[" + leg("CARD", Long.MAX_VALUE) + "," + leg("POINT", Long.MAX_VALUE) + "]")) {
            pay("k-" + System.nanoTime(), body(ORDER_REF, "\"ONLINE\"", legs, "mock-approve"))
                    .andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "AMOUNT_MISMATCH"));
        }
        assertThat(paymentCount()).isZero();
    }

    @Test
    void invalidBodyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", body(ORDER_REF, "\"ONLINE\"", "[{\"method\":\"CARD\",\"amount\":-1}]", "t"))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        pay("k-2", body(ORDER_REF, "\"WEB\"", "[" + CARD_80000 + "]", "t"))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        pay("k-3", body(ORDER_REF, "\"ONLINE\"", "[]", "t"))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        pay("k-4", "{not json").andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
    }

    @Test
    void amountMismatchReturns422() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 50000);

        pay("k-1", cardBody("mock-approve")).andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "AMOUNT_MISMATCH"));
    }

    @Test
    void serviceErrorsDoNotReflectRequestValues(CapturedOutput output) throws Exception {
        String secret = "SECRET-TOKEN-7c1d";
        String missingRef = "REF-reflect-4417";
        String mismatchRef = "REF-reflect-9902";
        testOrders.create(mismatchRef, Channel.ONLINE, 50000);

        MvcResult notFound = pay("k-1", body(missingRef, "\"ONLINE\"", "[" + CARD_80000 + "]", secret))
                .andExpect(problem(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND")).andReturn();
        MvcResult mismatch = pay("k-2", body(mismatchRef, "\"ONLINE\"", "[" + CARD_80000 + "]", secret))
                .andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "AMOUNT_MISMATCH")).andReturn();

        assertThat(notFound.getResponse().getContentAsString())
                .doesNotContain(secret).doesNotContain(missingRef);
        assertThat(mismatch.getResponse().getContentAsString())
                .doesNotContain(secret).doesNotContain(mismatchRef);
        assertThat(output.getAll()).doesNotContain(secret).doesNotContain(missingRef)
                .doesNotContain(mismatchRef);
    }

    @Test
    void fractionalAmountIsRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        int i = 0;
        for (String amount : List.of("80000.5", "1.5", "80000.0")) {
            pay("k-" + i++, body(ORDER_REF, "\"ONLINE\"",
                    "[{\"method\":\"CARD\",\"amount\":" + amount + "}]", "mock-approve"))
                    .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        }
        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    /** 오류 응답 공통 계약: HTTP 상태, 본문 status, problem+json, code, 비어 있지 않은 title·detail. */
    private static ResultMatcher problem(HttpStatus expected, String code) {
        return result -> {
            status().is(expected.value()).match(result);
            content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON).match(result);
            jsonPath("$.status").value(expected.value()).match(result);
            jsonPath("$.code").value(code).match(result);
            jsonPath("$.title").isNotEmpty().match(result);
            jsonPath("$.detail").isNotEmpty().match(result);
        };
    }

    /** 거부되어야 하는 POST: 400 INVALID_REQUEST이면서 결제 생성·결제사 호출이 없어야 한다. */
    private void assertRejected(String json) throws Exception {
        pay("k-" + System.nanoTime(), json).andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    private static final String VALID = "{\"orderRef\":\"O-2001\",\"channel\":\"ONLINE\","
            + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}";

    @Test
    void numericEnumsAreRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        for (String v : List.of("0", "1", "\"0\"", "\"1\"")) {
            assertRejected(VALID.replace("\"channel\":\"ONLINE\"", "\"channel\":" + v));
            assertRejected(VALID.replace("\"method\":\"CARD\"", "\"method\":" + v));
        }
    }

    @Test
    void duplicateFieldsAreRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        assertRejected(VALID.replace("\"amount\":80000", "\"amount\":1,\"amount\":80000"));
        assertRejected(VALID.replace("\"amount\":80000", "\"amount\":80000,\"amount\":80000"));
        assertRejected(VALID.replace("\"method\":\"CARD\"", "\"method\":\"CARD\",\"method\":\"CARD\""));
        assertRejected(VALID.replace("\"orderRef\":\"O-2001\"", "\"orderRef\":\"O-2001\",\"orderRef\":\"O-2001\""));
        assertRejected(VALID.replace("\"authToken\":\"mock-approve\"",
                "\"authToken\":\"mock-approve\",\"authToken\":\"mock-approve\""));
        assertRejected(VALID.replace("\"channel\":\"ONLINE\"", "\"channel\":\"ONLINE\",\"channel\":\"ONLINE\""));
    }

    @Test
    void wrongJsonTypesAreRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        assertRejected(VALID.replace("\"amount\":80000", "\"amount\":\"80000\""));
        assertRejected(VALID.replace("\"amount\":80000", "\"amount\":true"));
        assertRejected(VALID.replace("\"authToken\":\"mock-approve\"", "\"authToken\":true"));
        assertRejected(VALID.replace("\"authToken\":\"mock-approve\"", "\"authToken\":12345"));
        assertRejected(VALID.replace("\"orderRef\":\"O-2001\"", "\"orderRef\":2001"));
        assertRejected(VALID.replace("\"orderRef\":\"O-2001\"", "\"orderRef\":true"));
        assertRejected(VALID.replace("[{\"method\":\"CARD\",\"amount\":80000}]",
                "{\"method\":\"CARD\",\"amount\":80000}"));
    }

    @Test
    void trailingTokensAreRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        assertRejected(VALID + "{}");
    }

    @Test
    void malformedPaymentIdReturns400() throws Exception {
        for (String id : List.of("abc", "9223372036854775808")) {
            mockMvc.perform(get("/v1/payments/{id}", id).with(TestCallers.as(TestCallers.MEMBER)))
                    .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        }
    }

    @Test
    void getPaymentReturnsView() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        long id = idOf(pay("k-1", cardBody("mock-approve")).andExpect(status().isCreated()));

        mockMvc.perform(get("/v1/payments/{id}", id).with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(id))
                .andExpect(jsonPath("$.status").value("PAID"));
    }

    @Test
    void getUnknownPaymentReturns404() throws Exception {
        mockMvc.perform(get("/v1/payments/{id}", 999999).with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(problem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND"));
    }

    @Test
    void tooLongAuthTokenAndOrderRefAreRejected() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        assertRejected(cardBody("t".repeat(513)));
        assertRejected(body("o".repeat(65), "\"ONLINE\"", "[" + CARD_80000 + "]", "mock-approve"));
        pay("k-ok", cardBody("t".repeat(512))).andExpect(status().is2xxSuccessful());
    }

    @Test
    void completionFailureReturns202WithoutLeakingMessage(CapturedOutput output) throws Exception {
        String sentinel = "SENTINEL-TX2-5521";
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        doThrow(new RuntimeException(sentinel)).when(completion).applyResult(anyLong(), any());

        MvcResult result = pay("k-1", cardBody("mock-approve")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PROCESSING")).andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(sentinel);
        assertThat(output.getAll()).doesNotContain(sentinel);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_attempt", String.class))
                .isEqualTo("SENDING");
    }

    @Test
    void gatewayRuntimeExceptionReturns202WithoutLeakingMessage(CapturedOutput output) throws Exception {
        String sentinel = "SENTINEL-GW-8830";
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        doThrow(new IllegalStateException(sentinel)).when(gateway).authorize(any());

        MvcResult result = pay("k-1", cardBody("mock-approve")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PROCESSING")).andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(sentinel);
        assertThat(output.getAll()).doesNotContain(sentinel);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_attempt", String.class))
                .isEqualTo("SENDING");
    }

    // ---------- 취소 API ----------

    private ResultActions cancel(String key, String id) throws Exception {
        MockHttpServletRequestBuilder request = post("/v1/payments/" + id + "/cancel")
                .with(TestCallers.as(TestCallers.MEMBER));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request);
    }

    private long paidPaymentId(String orderRef) throws Exception {
        testOrders.create(orderRef, Channel.ONLINE, 80000);
        return idOf(pay("pay-" + orderRef, body(orderRef, "\"ONLINE\"", "[" + CARD_80000 + "]", "mock-approve"))
                .andExpect(status().isCreated()));
    }

    private String authorizationExtTxId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", String.class, paymentId);
    }

    @Test
    void cancelResponseCodes() throws Exception {
        // 200
        long canceled = paidPaymentId("O-7001");
        cancel("c-1", String.valueOf(canceled)).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(canceled))
                .andExpect(jsonPath("$.status").value("CANCELED"));

        // 202: 응답 시간 초과로 미확정
        long unknown = paidPaymentId("O-7002");
        mockGateway.armCancellationFault(authorizationExtTxId(unknown), "DELAY_AFTER_SAVE", 3000);
        cancel("c-2", String.valueOf(unknown)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("CANCELING"));

        // 422: 거절 코드는 응답에 넣지 않는다
        long rejected = paidPaymentId("O-7003");
        mockGateway.armCancellationFault(authorizationExtTxId(rejected), "REJECT", 0);
        cancel("c-3", String.valueOf(rejected)).andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "CANCEL_REJECTED"))
                .andExpect(jsonPath("$.rejectCode").doesNotExist());

        // 409: 승인 실패 결제
        testOrders.create("O-7004", Channel.ONLINE, 80000);
        long failed = idOf(pay("k-f", body("O-7004", "\"ONLINE\"", "[" + CARD_80000 + "]", "mock-decline"))
                .andExpect(status().isCreated()));
        cancel("c-4", String.valueOf(failed)).andExpect(problem(HttpStatus.CONFLICT, "PAYMENT_NOT_CANCELABLE"));
    }

    @Test
    void cancelRequiresIdempotencyKey() throws Exception {
        long paymentId = paidPaymentId("O-7005");

        cancel(null, String.valueOf(paymentId))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED"));
        cancel("  ", String.valueOf(paymentId))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED"));
        cancel("k".repeat(101), String.valueOf(paymentId))
                .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        cancel("k".repeat(100), String.valueOf(paymentId)).andExpect(status().isOk());
    }

    @Test
    void duplicateIdempotencyKeyHeadersOnPayAre400AndCreateNothing() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        for (String[] keys : new String[][] {{"dup-k", "dup-k"}, {"dup-a", "dup-b"}}) {
            mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(cardBody("mock-approve")).header("Idempotency-Key", keys[0])
                    .header("Idempotency-Key", keys[1]))
                    .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        }

        assertThat(paymentCount()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_request", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_attempt", Long.class)).isZero();
    }

    @Test
    void duplicateIdempotencyKeyHeadersOnCancelAre400AndCreateNothing() throws Exception {
        long paymentId = paidPaymentId("O-7006");
        long attempts = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_attempt", Long.class);

        for (String[] keys : new String[][] {{"dup-k", "dup-k"}, {"dup-a", "dup-b"}}) {
            mockMvc.perform(post("/v1/payments/" + paymentId + "/cancel").with(TestCallers.as(TestCallers.MEMBER))
                    .header("Idempotency-Key", keys[0])
                    .header("Idempotency-Key", keys[1]))
                    .andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
        }

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'", Long.class))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_attempt", Long.class))
                .isEqualTo(attempts);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId))
                .isEqualTo("PAID");
    }

    @Test
    void cancelUnknownPaymentIs404WithoutIdempotencyRow() throws Exception {
        cancel("c-1", "999999").andExpect(problem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT'", Long.class))
                .isZero();
    }

    @Test
    void cancelNonNumericIdIs400() throws Exception {
        cancel("c-1", "abc").andExpect(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"));
    }

    @Test
    void getShowsCancelingAndCanceled() throws Exception {
        long canceling = paidPaymentId("O-7006");
        mockGateway.armCancellationFault(authorizationExtTxId(canceling), "DELAY_AFTER_SAVE", 3000);
        cancel("c-1", String.valueOf(canceling)).andExpect(status().isAccepted());
        mockMvc.perform(get("/v1/payments/" + canceling).with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELING"))
                .andExpect(jsonPath("$.legs[0].status").value("CANCELING"));

        long canceled = paidPaymentId("O-7007");
        cancel("c-2", String.valueOf(canceled)).andExpect(status().isOk());
        mockMvc.perform(get("/v1/payments/" + canceled).with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"))
                .andExpect(jsonPath("$.legs[0].status").value("CANCELED"));
    }

    private static String compositeBody() {
        return body(ORDER_REF, "\"ONLINE\"", "[" + leg("CARD", 60000) + "," + leg("POINT", 20000) + "]",
                "mock-approve");
    }

    @Test
    void approvedCompositePaymentReturns201WithBothLegs() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        earnPoints(30000);

        pay("k-1", compositeBody()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.amount").value(80000))
                .andExpect(jsonPath("$.legs.length()").value(2))
                .andExpect(jsonPath("$.legs[0].method").value("CARD"))
                .andExpect(jsonPath("$.legs[0].amount").value(60000))
                .andExpect(jsonPath("$.legs[0].status").value("APPROVED"))
                .andExpect(jsonPath("$.legs[1].method").value("POINT"))
                .andExpect(jsonPath("$.legs[1].amount").value(20000))
                .andExpect(jsonPath("$.legs[1].status").value("APPROVED"));
    }

    @Test
    void compositePaymentWithInsufficientPointsReturns422() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        earnPoints(10000);

        pay("k-1", compositeBody()).andExpect(problem(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_POINTS"));

        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }
}
