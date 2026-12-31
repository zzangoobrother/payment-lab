package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.bulkhead.Bulkhead;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 매장 몫을 남기는 승인 한도를 결제 API로 본다(Phase 6a 설계 5.4). 전체 20, 매장 몫 4다. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "payment.gateway.resilience.pos-reserved-concurrent-calls=4")
class ChannelIsolationTest extends RecoveryScenarios {

    private static final Caller TERMINAL = TestCallers.terminal("T-01");
    private static final int ONLINE_SLOTS = 16;
    private static final int TOTAL_SLOTS = 20;

    @Autowired
    MockMvc mockMvc;

    /** 테스트가 점유한 자리. 컨텍스트가 캐시에 남으므로 반드시 돌려준다. */
    private final List<Runnable> releases = new ArrayList<>();

    private record Response(int status, String body) {

        String paymentStatus() {
            return JsonPath.read(body, "$.status");
        }

        long paymentId() {
            return JsonPath.<Number>read(body, "$.paymentId").longValue();
        }
    }

    @BeforeEach
    void routeAThenB() {
        routePolicies.activate("test-channel-ab", List.of(Rule.of("*", "*", "A", "B")));
    }

    @AfterEach
    void restore() {
        releases.forEach(Runnable::run);
        routePolicies.restoreSeed();
        providerCircuits.resetAll();
    }

    private Response pay(Caller caller, Channel channel) throws Exception {
        String orderRef = "O-CH-" + channel;
        testOrders.create(orderRef, channel, AMOUNT);
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"" + channel.name()
                + "\",\"legs\":[{\"method\":\"CARD\",\"amount\":" + AMOUNT + "}],\"authToken\":\"mock-approve\"}";
        MockHttpServletResponse response = mockMvc.perform(post("/v1/payments").with(TestCallers.as(caller))
                .header("Idempotency-Key", "K-CH-" + channel)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse();
        return new Response(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    /** 진행 중인 온라인 승인처럼 온라인 상한과 전체 한도를 함께 쥔다. */
    private void occupyOnline(String provider, int count) {
        Bulkhead onlineLimit = providerCircuits.onlineLimit(provider).orElseThrow();
        for (int i = 0; i < count; i++) {
            assertThat(onlineLimit.tryAcquirePermission()).isTrue();
            releases.add(onlineLimit::onComplete);
        }
        occupyTotal(provider, count);
    }

    private void occupyTotal(String provider, int count) {
        Bulkhead total = providerCircuits.bulkhead(provider);
        for (int i = 0; i < count; i++) {
            assertThat(total.tryAcquirePermission()).isTrue();
            releases.add(total::onComplete);
        }
    }

    private List<Map<String, Object>> attempts(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT a.provider, a.status, a.not_sent_reason FROM payment_attempt a
                JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? ORDER BY a.attempt_no""", paymentId);
    }

    private static void assertAttempt(Map<String, Object> attempt, String provider, String status,
            String notSentReason) {
        assertThat(attempt.get("provider")).isEqualTo(provider);
        assertThat(attempt.get("status")).isEqualTo(status);
        assertThat(attempt.get("not_sent_reason")).isEqualTo(notSentReason);
    }

    /** 어느 결제사에도 보내지 않고 FAILED가 된 결제. */
    private void assertNotSentAnywhere(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        assertThat(response.paymentStatus()).isEqualTo("FAILED");
        List<Map<String, Object>> attempts = attempts(response.paymentId());
        assertThat(attempts).hasSize(2);
        assertAttempt(attempts.get(0), "A", "NOT_SENT", "BULKHEAD_FULL");
        assertAttempt(attempts.get(1), "B", "NOT_SENT", "BULKHEAD_FULL");
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    @Test
    void posIsPaidWhileOnlineIsFull() throws Exception {
        occupyOnline("A", ONLINE_SLOTS);
        occupyOnline("B", ONLINE_SLOTS);

        Response online = pay(TestCallers.MEMBER, Channel.ONLINE);
        assertNotSentAnywhere(online);

        Response pos = pay(TERMINAL, Channel.POS);
        assertThat(pos.status()).as(pos.body()).isEqualTo(201);
        assertThat(pos.paymentStatus()).isEqualTo("PAID");
        List<Map<String, Object>> attempts = attempts(pos.paymentId());
        assertThat(attempts).hasSize(1);
        assertAttempt(attempts.getFirst(), "A", "SUCCEEDED", null);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
    }

    /** 우회한 승인에도 원래 채널의 한도가 적용된다. */
    @Test
    void failoverKeepsTheChannelLimit() throws Exception {
        occupyTotal("A", TOTAL_SLOTS);
        occupyOnline("B", ONLINE_SLOTS);

        Response online = pay(TestCallers.MEMBER, Channel.ONLINE);
        assertNotSentAnywhere(online);

        Response pos = pay(TERMINAL, Channel.POS);
        assertThat(pos.status()).as(pos.body()).isEqualTo(201);
        assertThat(pos.paymentStatus()).isEqualTo("PAID");
        List<Map<String, Object>> attempts = attempts(pos.paymentId());
        assertThat(attempts).hasSize(2);
        assertAttempt(attempts.get(0), "A", "NOT_SENT", "BULKHEAD_FULL");
        assertAttempt(attempts.get(1), "B", "SUCCEEDED", null);
        assertThat(mockGatewayB.stats().approvedCount()).isEqualTo(1);
    }
}
