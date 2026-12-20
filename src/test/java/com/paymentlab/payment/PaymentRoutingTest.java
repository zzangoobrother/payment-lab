package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 카드 유형별 라우팅과 TX1의 결제사 없음(503) 처리를 API 수준에서 검증한다. */
@AutoConfigureMockMvc
class PaymentRoutingTest extends IntegrationTest {

    private static final String ORDER_REF = "O-RT";

    @Autowired
    MockMvc mockMvc;

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
    }

    private ResultActions pay(String key, String cardGroupJson) throws Exception {
        String body = "{\"orderRef\":\"" + ORDER_REF + "\",\"channel\":\"ONLINE\","
                + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\""
                + (cardGroupJson == null ? "" : ",\"cardGroup\":" + cardGroupJson) + "}";
        MockHttpServletRequestBuilder request = post("/v1/payments")
                .contentType(MediaType.APPLICATION_JSON).content(body).header("Idempotency-Key", key);
        return mockMvc.perform(request);
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private String attemptColumn(String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM payment_attempt", String.class);
    }

    @Test
    void premiumCardGoesToBFirst() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", "\"PREMIUM\"").andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PAID"));

        assertThat(attemptColumn("provider")).isEqualTo("B");
        assertThat(attemptColumn("route_policy_version")).isEqualTo("2026-12-20.1");
        assertThat(jdbcTemplate.queryForObject("SELECT card_group FROM payment", String.class))
                .isEqualTo("PREMIUM");
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void defaultCardGoesToA() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", null).andExpect(status().isCreated());

        assertThat(attemptColumn("provider")).isEqualTo("A");
        assertThat(jdbcTemplate.queryForObject("SELECT card_group FROM payment", String.class))
                .isEqualTo("GENERAL");
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    @Test
    void openCircuitIsSkippedAtTx1() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        pay("k-1", null).andExpect(status().isCreated());

        assertThat(attemptColumn("provider")).isEqualTo("B");
        assertThat(mockGatewayB.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void allCircuitsOpenIs503AndNothingSaved() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
        providerCircuits.circuitBreaker("B").transitionToForcedOpenState();

        pay("k-1", null).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PROVIDER_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("결제사를 사용할 수 없습니다"));

        assertThat(count("payment")).isZero();
        assertThat(count("idempotency_request")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();

        providerCircuits.resetAll();
        pay("k-1", null).andExpect(status().isCreated());
    }

    @Test
    void replayAndValidationWinOver503() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        pay("k-1", null).andExpect(status().isCreated());
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();
        providerCircuits.circuitBreaker("B").transitionToForcedOpenState();

        // 재생은 200
        pay("k-1", null).andExpect(status().isOk());
        // 활성 결제가 있는 주문은 409
        pay("k-2", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_ALREADY_HAS_ACTIVE_PAYMENT"));
        // 없는 주문은 404
        mockMvc.perform(post("/v1/payments").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k-3")
                .content("{\"orderRef\":\"NOPE\",\"channel\":\"ONLINE\","
                        + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}"))
                .andExpect(status().isNotFound());
        // 금액 불일치는 422
        testOrders.create("O-RT2", Channel.ONLINE, 50000);
        mockMvc.perform(post("/v1/payments").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k-4")
                .content("{\"orderRef\":\"O-RT2\",\"channel\":\"ONLINE\","
                        + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void invalidCardGroupIs400() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        int i = 0;
        for (String bad : new String[] {"\"premium\"", "\"*\"", "\"" + "P".repeat(17) + "\"", "\"\""}) {
            pay("k-bad-" + i++, bad).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        assertThat(count("payment")).isZero();
        assertThat(count("idempotency_request")).isZero();
    }

    @Test
    void cardGroupChangesIdempotencyHash() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        pay("k-1", null).andExpect(status().isCreated());

        pay("k-1", "\"PREMIUM\"").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        // 생략과 GENERAL 명시는 같은 요청이다
        pay("k-1", "\"GENERAL\"").andExpect(status().isOk());
    }
}
