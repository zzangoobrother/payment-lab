package com.paymentlab.ops.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 토큰 설정이 비어 있으면 운영 API 전체가 닫힌다. 토큰이 다른 컨텍스트가 필요해 별도 클래스로 둔다. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "payment.ops.token=")
class OpsDisabledTest extends IntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void emptyConfiguredTokenDisablesOps() throws Exception {
        // 올바른 듯한 헤더(빈 토큰 포함)도 모두 거부한다
        for (String token : new String[] {"", " ", "test-ops-token"}) {
            mockMvc.perform(get("/v1/ops/recovery-tasks").header("X-Ops-Token", token)
                    .header("X-Operator-Id", "op-1"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));
        }
        mockMvc.perform(post("/v1/ops/recovery-tasks/1/retry").header("X-Ops-Token", "")
                .header("X-Operator-Id", "op-1")).andExpect(status().isUnauthorized());
    }
}
