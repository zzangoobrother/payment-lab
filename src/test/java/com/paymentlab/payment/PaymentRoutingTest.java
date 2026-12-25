package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentPreparation;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
    @Autowired
    PaymentPreparation preparation;

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
    }

    private ResultActions pay(String key, String cardGroupJson) throws Exception {
        String body = "{\"orderRef\":\"" + ORDER_REF + "\",\"channel\":\"ONLINE\","
                + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\""
                + (cardGroupJson == null ? "" : ",\"cardGroup\":" + cardGroupJson) + "}";
        MockHttpServletRequestBuilder request = post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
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
        mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k-3")
                .content("{\"orderRef\":\"NOPE\",\"channel\":\"ONLINE\","
                        + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}"))
                .andExpect(status().isNotFound());
        // 금액 불일치는 422
        testOrders.create("O-RT2", Channel.ONLINE, 50000);
        mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k-4")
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

    private PreparedPayment prepare(String key, String cardGroup) {
        return preparation.prepareAndClaim(new PayCommand(TestCallers.MEMBER, key, ORDER_REF, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve", cardGroup));
    }

    @Test
    void preparedPaymentCarriesRemainingProvidersAndPolicyVersion() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        PreparedPayment general = prepare("k-g", "GENERAL");

        assertThat(general.ownedByCaller()).isTrue();
        assertThat(general.request().provider()).isEqualTo("A");
        assertThat(general.remainingProviders()).containsExactly("B");
        assertThat(general.policyVersion()).isEqualTo(attemptColumn("route_policy_version"));

        // 같은 키 재생
        PreparedPayment replay = prepare("k-g", "GENERAL");
        assertThat(replay.ownedByCaller()).isFalse();
        assertThat(replay.request()).isNull();
        assertThat(replay.policyVersion()).isNull();
        assertThat(replay.remainingProviders()).isEmpty();
    }

    @Test
    void preparedPremiumGoesToBWithRemainingA() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        PreparedPayment premium = prepare("k-p", "PREMIUM");

        assertThat(premium.request().provider()).isEqualTo("B");
        assertThat(premium.remainingProviders()).containsExactly("A");
        assertThat(premium.policyVersion()).isEqualTo(attemptColumn("route_policy_version"));
    }

    @Test
    void preparedWithOpenCircuitHasNoRemaining() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        PreparedPayment prepared = prepare("k-o", "GENERAL");

        assertThat(prepared.request().provider()).isEqualTo("B");
        assertThat(prepared.remainingProviders()).isEmpty();
        assertThat(prepared.policyVersion()).isEqualTo(attemptColumn("route_policy_version"));
    }

    @Test
    void activatedPolicyCreatedAtIsUtcTestClockTime() {
        Instant at = Instant.parse("2026-12-20T03:04:05.123456Z");
        testTime.set(at);

        routePolicies.activate("test-created-at", List.of(TestRoutePolicies.Rule.of("*", "*", "A")));

        LocalDateTime stored = jdbcTemplate.queryForObject(
                "SELECT created_at FROM route_policy_version WHERE version = 'test-created-at'",
                LocalDateTime.class);
        assertThat(stored).isEqualTo(LocalDateTime.ofInstant(at, ZoneOffset.UTC));
    }

    @Test
    void sixteenCharCardGroupIsAccepted() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-16", "\"" + "P".repeat(16) + "\"").andExpect(status().isCreated());

        assertThat(jdbcTemplate.queryForObject("SELECT card_group FROM payment", String.class))
                .isEqualTo("P".repeat(16));
    }

    @Test
    void premiumFallsBackToANextInPolicyOrderWhenBIsOpen() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        providerCircuits.circuitBreaker("B").transitionToForcedOpenState();

        pay("k-1", "\"PREMIUM\"").andExpect(status().isCreated());

        assertThat(attemptColumn("provider")).isEqualTo("A");
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    @Test
    void defaultAttemptUsesSeedPolicyVersionAndResponseHidesCardGroup() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        pay("k-1", "\"PREMIUM\"").andExpect(status().isCreated()).andExpect(jsonPath("$.cardGroup").doesNotExist());

        assertThat(attemptColumn("route_policy_version")).isEqualTo(TestRoutePolicies.SEED_VERSION);
    }
}
