package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PaymentApiTest extends IntegrationTest {

    private static final String ORDER_REF = "O-2001";
    private static final String CARD_80000 = "{\"method\":\"CARD\",\"amount\":80000}";

    @Autowired
    MockMvc mockMvc;

    private static String body(String orderRef, String channel, String legs, String token) {
        return "{\"orderRef\":\"" + orderRef + "\",\"channel\":" + channel + ",\"legs\":" + legs
                + ",\"authToken\":\"" + token + "\"}";
    }

    private static String cardBody(String token) {
        return body(ORDER_REF, "\"ONLINE\"", "[" + CARD_80000 + "]", token);
    }

    private ResultActions pay(String key, String json) throws Exception {
        MockHttpServletRequestBuilder request = post("/v1/payments")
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
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void missingIdempotencyKeyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay(null, cardBody("mock-approve")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
        pay("  ", cardBody("mock-approve")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
    }

    @Test
    void tooLongIdempotencyKeyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k".repeat(101), cardBody("mock-approve")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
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
                List.of(new LegRequest(PaymentMethod.CARD, 80000)), secret);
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
                "[" + card + "," + point + "]",
                "[" + point + "," + point + "]",
                "[" + point + "]",
                "[{\"method\":\"CARD\",\"amount\":0}]");

        int i = 0;
        for (String legs : invalidLegs) {
            pay("k-" + i++, body(ORDER_REF, "\"ONLINE\"", legs, "mock-approve"))
                    .andExpect(status().isBadRequest());
        }
        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void invalidBodyReturns400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", body(ORDER_REF, "\"ONLINE\"", "[{\"method\":\"CARD\",\"amount\":-1}]", "t"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        pay("k-2", body(ORDER_REF, "\"WEB\"", "[" + CARD_80000 + "]", "t"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        pay("k-3", body(ORDER_REF, "\"ONLINE\"", "[]", "t"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        pay("k-4", "{not json").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void amountMismatchReturns422() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 50000);

        pay("k-1", cardBody("mock-approve")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("AMOUNT_MISMATCH"));
    }

    @Test
    void serviceErrorsDoNotReflectRequestValues(CapturedOutput output) throws Exception {
        String secret = "SECRET-TOKEN-7c1d";
        String missingRef = "REF-reflect-4417";
        String mismatchRef = "REF-reflect-9902";
        testOrders.create(mismatchRef, Channel.ONLINE, 50000);

        MvcResult notFound = pay("k-1", body(missingRef, "\"ONLINE\"", "[" + CARD_80000 + "]", secret))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND")).andReturn();
        MvcResult mismatch = pay("k-2", body(mismatchRef, "\"ONLINE\"", "[" + CARD_80000 + "]", secret))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("AMOUNT_MISMATCH")).andReturn();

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
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        assertThat(paymentCount()).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void getPaymentReturnsView() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        long id = idOf(pay("k-1", cardBody("mock-approve")).andExpect(status().isCreated()));

        mockMvc.perform(get("/v1/payments/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(id))
                .andExpect(jsonPath("$.status").value("PAID"));
    }

    @Test
    void getUnknownPaymentReturns404() throws Exception {
        mockMvc.perform(get("/v1/payments/{id}", 999999)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }
}
