package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.payment.application.Caller;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 신원이 없거나 틀린 결제 API 요청은 401이고 아무것도 만들지 않는다. */
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ClientAuthTest extends IntegrationTest {

    private static final String TOKEN = "X-Client-Token";
    private static final String MEMBER_ID = "X-Member-Id";
    private static final String TERMINAL_ID = "X-Terminal-Id";
    private static final String ORDER_REF = "O-5001";
    private static final String BODY = "{\"orderRef\":\"" + ORDER_REF + "\",\"channel\":\"ONLINE\","
            + "\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}";

    @Autowired
    MockMvc mockMvc;

    /** 이름, 값 순서의 헤더 쌍. */
    private static String[] headers(String... pairs) {
        return pairs;
    }

    private static MockHttpServletRequestBuilder createRequest() {
        return post("/v1/payments").header("Idempotency-Key", "k-1")
                .contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    /** 생성·조회·취소 모두 401이고 결제 흐름이 시작되지 않았음을 확인한다. */
    private void assertUnauthorized(List<String[]> cases) throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);

        for (String[] pairs : cases) {
            for (MockHttpServletRequestBuilder request : List.of(createRequest(), get("/v1/payments/1"),
                    post("/v1/payments/1/cancel").header("Idempotency-Key", "c-1"))) {
                for (int i = 0; i < pairs.length; i += 2) {
                    request.header(pairs[i], pairs[i + 1]);
                }
                mockMvc.perform(request)
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            }
        }

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_request", Long.class)).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void missingOrWrongTokenIs401() throws Exception {
        assertUnauthorized(List.of(
                headers(MEMBER_ID, "1"),
                headers(TOKEN, "wrong", MEMBER_ID, "1"),
                headers(TOKEN, ONLINE_TOKEN.toUpperCase(Locale.ROOT), MEMBER_ID, "1")));
    }

    @Test
    void missingOrMalformedMemberIdIs401() throws Exception {
        List<String[]> cases = new ArrayList<>();
        cases.add(headers(TOKEN, ONLINE_TOKEN));
        for (String memberId : List.of("", "0", "-1", "01", "+1", "1,1", "１", "9223372036854775808", "abc")) {
            cases.add(headers(TOKEN, ONLINE_TOKEN, MEMBER_ID, memberId));
        }
        assertUnauthorized(cases);
    }

    @Test
    void missingOrMalformedTerminalIdIs401() throws Exception {
        List<String[]> cases = new ArrayList<>();
        cases.add(headers(TOKEN, POS_TOKEN));
        for (String terminalId : List.of("", "T 01", "T".repeat(65))) {
            cases.add(headers(TOKEN, POS_TOKEN, TERMINAL_ID, terminalId));
        }
        assertUnauthorized(cases);
    }

    @Test
    void duplicateHeadersAre401() throws Exception {
        assertUnauthorized(List.of(
                headers(TOKEN, ONLINE_TOKEN, TOKEN, ONLINE_TOKEN, MEMBER_ID, "1"),
                headers(TOKEN, ONLINE_TOKEN, MEMBER_ID, "1", MEMBER_ID, "1"),
                headers(TOKEN, POS_TOKEN, TERMINAL_ID, "T-01", TERMINAL_ID, "T-01"),
                headers(TOKEN, ONLINE_TOKEN, MEMBER_ID, "1", TERMINAL_ID, "T-01", TERMINAL_ID, "T-01"),
                headers(TOKEN, POS_TOKEN, TERMINAL_ID, "T-01", MEMBER_ID, "1", MEMBER_ID, "1")));
    }

    @Test
    void identityOfOtherKindIs401() throws Exception {
        assertUnauthorized(List.of(
                headers(TOKEN, ONLINE_TOKEN, MEMBER_ID, "1", TERMINAL_ID, "T-01"),
                headers(TOKEN, ONLINE_TOKEN, TERMINAL_ID, "T-01"),
                headers(TOKEN, POS_TOKEN, MEMBER_ID, "1", TERMINAL_ID, "T-01"),
                headers(TOKEN, POS_TOKEN, MEMBER_ID, "1")));
    }

    @Test
    void unknownPathUnderPaymentsRequiresIdentity() throws Exception {
        mockMvc.perform(get("/v1/payments/1/none"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(get("/v1/payments/1/none").with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(status().isNotFound());
    }

    @Test
    void alternatePathFormsDoNotBypassIdentity() throws Exception {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
        String created = mockMvc.perform(createRequest().with(TestCallers.as(TestCallers.MEMBER)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = created.replaceAll(".*\"paymentId\":(\\d+).*", "$1");
        // 숫자의 퍼센트 인코딩은 %3N이다
        String encodedId = id.replaceAll("(\\d)", "%3$1");

        for (MockHttpServletRequestBuilder request : List.of(
                get(URI.create("/v1/payments/" + encodedId)),
                get(URI.create("/v1/payments;a=b/" + id)),
                head("/v1/payments/" + id))) {
            MockHttpServletResponse response = mockMvc.perform(request)
                    .andExpect(status().isUnauthorized()).andReturn().getResponse();
            assertThat(response.getContentAsString()).doesNotContain("\"paymentId\"");
        }
    }

    @Test
    void unauthorizedResponseAndLogDoNotContainTokens(CapturedOutput output) throws Exception {
        String body = mockMvc.perform(createRequest().header(TOKEN, ONLINE_TOKEN).header(MEMBER_ID, "abc"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain(ONLINE_TOKEN);
        assertThat(output.getAll()).doesNotContain(ONLINE_TOKEN);
    }

    @Test
    void mvcTraceLogDoesNotContainTokens(CapturedOutput output) throws Exception {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        String logger = "org.springframework.web";
        // 설정한 적이 없으면 null이고, null로 되돌리면 상위 수준을 다시 따른다
        LogLevel original = logging.getLoggerConfiguration(logger) == null ? null
                : logging.getLoggerConfiguration(logger).getConfiguredLevel();
        logging.setLogLevel(logger, LogLevel.TRACE);
        try {
            testOrders.create(ORDER_REF, Channel.ONLINE, 80000);
            testOrders.create("O-5002", Channel.POS, 80000);
            payViewAndCancel(TestCallers.MEMBER, "k-1", BODY);
            payViewAndCancel(TestCallers.terminal("T-01"), "k-2",
                    BODY.replace(ORDER_REF, "O-5002").replace("ONLINE", "POS"));
        } finally {
            logging.setLogLevel(logger, original);
        }

        // TRACE 인자 로그가 찍히지 않으면 아래 검사는 아무것도 확인하지 못한다
        assertThat(output.getAll()).contains("Arguments:");
        assertThat(output.getAll().lines()
                .filter(line -> line.contains(ONLINE_TOKEN) || line.contains(POS_TOKEN))).isEmpty();
    }

    private void payViewAndCancel(Caller caller, String key, String body) throws Exception {
        String created = mockMvc.perform(post("/v1/payments").with(TestCallers.as(caller))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = created.replaceAll(".*\"paymentId\":(\\d+).*", "$1");
        mockMvc.perform(get("/v1/payments/" + id).with(TestCallers.as(caller))).andExpect(status().isOk());
        mockMvc.perform(post("/v1/payments/" + id + "/cancel").with(TestCallers.as(caller))
                .header("Idempotency-Key", "c-" + key)).andExpect(status().isOk());
    }
}
