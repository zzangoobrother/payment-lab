package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 영업일 마감 운영 API(4c 설계 5.9). */
@AutoConfigureMockMvc
class OpsSettlementCloseApiTest extends IntegrationTest {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-kim_1";
    private static final String RATES = """
            [{"provider":"B","feeRate":0.02},{"provider":"A","feeRate":0.025}]""";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions postRaw(String body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/fee-policies")).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    /** 요율은 적힌 자릿수 그대로 보내야 하므로 JSON 조각을 그대로 넣는다. */
    private ResultActions register(String version, String effectiveFrom, String rates, String reason)
            throws Exception {
        return postRaw("{\"version\":" + jsonMapper.writeValueAsString(version)
                + ",\"effectiveFrom\":" + jsonMapper.writeValueAsString(effectiveFrom)
                + ",\"rates\":" + rates
                + ",\"reason\":" + jsonMapper.writeValueAsString(reason) + "}");
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private List<Long> rowCounts() {
        return List.of(
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_policy_version", Long.class),
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_fee_rule", Long.class));
    }

    private List<Map<String, Object>> auditLogs() {
        return jdbcTemplate.queryForList("SELECT operator_id, action, target_type, target_id, before_state,"
                + " after_state FROM ops_audit_log ORDER BY id");
    }

    private void assertBadRequest(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void registersFeePolicyAndListsIt() throws Exception {
        JsonNode created = json(register("2", "2026-12-16", RATES, "요율 인상").andExpect(status().isCreated()));

        assertThat(created.get("version").asString()).isEqualTo("2");
        assertThat(created.get("effectiveFrom").asString()).isEqualTo("2026-12-16");
        assertThat(created.get("registeredBy").asString()).isEqualTo(OPERATOR);
        assertThat(created.get("reason").asString()).isEqualTo("요율 인상");
        assertThat(created.get("registeredAt").asString()).isEqualTo("2026-12-16T01:00:00Z");
        assertThat(created.get("reconciledAt").isNull()).isTrue();
        assertThat(created.get("rates").valueStream().map(rate -> rate.get("provider").asString()))
                .containsExactly("A", "B");
        assertThat(created.get("rates").get(0).get("feeRate").decimalValue()).isEqualByComparingTo("0.025");

        JsonNode listed = json(mockMvc.perform(authed(get(BASE + "/fee-policies"))).andExpect(status().isOk()));
        assertThat(listed.get("items").valueStream().map(item -> item.get("version").asString()))
                .containsExactly("1", "2");
        assertThat(listed.get("items").get(1)).isEqualTo(created);
        assertThat(listed.get("items").get(0).get("reconciledAt").isNull()).isFalse();

        assertThat(auditLogs()).containsExactly(Map.of("operator_id", OPERATOR, "action", "REGISTER_FEE_POLICY",
                "target_type", "FEE_POLICY_VERSION", "target_id", created.get("seq").asLong(),
                "before_state", "NONE", "after_state", "REGISTERED"));
    }

    @Test
    void replayIs200AndChangedContentIs409() throws Exception {
        JsonNode created = json(register("2", "2026-12-16", RATES, "처음").andExpect(status().isCreated()));

        JsonNode replayed = json(register("2", "2026-12-16", RATES, "재전송").andExpect(status().isOk()));

        assertThat(replayed).isEqualTo(created);
        register("2", "2026-12-17", RATES, "시작일 변경").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FEE_POLICY_VERSION_CONFLICT"));
        register("2", "2026-12-16", RATES.replace("0.025", "0.03"), "요율 변경").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FEE_POLICY_VERSION_CONFLICT"));
        assertThat(auditLogs()).hasSize(1);
    }

    @Test
    void rejectsMalformedRatesWithoutStoringAnything() throws Exception {
        List<Long> before = rowCounts();

        for (String rate : List.of("-0.01", "1", "1.0", "0.0000001", "0.0150000", "null", "\"abc\"")) {
            assertBadRequest(register("2", "2026-12-16", "[{\"provider\":\"A\",\"feeRate\":" + rate + "}]", "사유"));
        }
        for (String rates : List.of(
                "[]",
                "null",
                "[null]",
                "[{\"provider\":\"A\",\"feeRate\":0.01},{\"provider\":\"A\",\"feeRate\":0.02}]",
                "[{\"provider\":\"C\",\"feeRate\":0.01}]",
                "[{\"provider\":\"a\",\"feeRate\":0.01}]",
                "[{\"provider\":null,\"feeRate\":0.01}]",
                "[{\"provider\":\"A\"}]")) {
            assertBadRequest(register("2", "2026-12-16", rates, "사유"));
        }
        assertThat(rowCounts()).isEqualTo(before);
        assertThat(auditLogs()).isEmpty();

        register("2", "2026-12-16", "[{\"provider\":\"A\",\"feeRate\":1e-2}]", "사유").andExpect(status().isCreated());
        assertThat(jdbcTemplate.queryForObject("SELECT fee_rate FROM settlement_fee_rule WHERE version = '2'",
                java.math.BigDecimal.class)).hasToString("0.010000");
    }

    @Test
    void rejectsBadVersionDateAndReason() throws Exception {
        List<Long> before = rowCounts();

        for (String version : new String[] {"", "   ", "v".repeat(33), null}) {
            assertBadRequest(register(version, "2026-12-16", RATES, "사유"));
        }
        for (String date : new String[] {"2026-13-01", "2026/12/16", "", null}) {
            assertBadRequest(register("2", date, RATES, "사유"));
        }
        for (String reason : new String[] {"", "  ", "사".repeat(201), null}) {
            assertBadRequest(register("2", "2026-12-16", RATES, reason));
        }
        assertThat(rowCounts()).isEqualTo(before);

        // 길이 상한은 그대로 받는다
        register("v".repeat(32), "2026-12-16", RATES, "사".repeat(200)).andExpect(status().isCreated());
    }
}
