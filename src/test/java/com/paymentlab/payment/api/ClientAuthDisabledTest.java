package com.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.payment.application.ClientProperties;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** 한 채널의 비밀값이 비어 있으면 그 채널만 닫힌다. 설정이 다른 컨텍스트가 필요해 별도 클래스로 둔다. */
@AutoConfigureMockMvc
// 이 클래스만 쓰는 설정이라 끝나면 컨텍스트를 닫는다. 전체 실행은 테스트 힙(512MB)이 거의 차 있어 캐시를 늘리지 않는다
@DirtiesContext
@TestPropertySource(properties = "payment.client.online-token=")
class ClientAuthDisabledTest extends IntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void emptyOnlineTokenDisablesOnlyOnline() throws Exception {
        for (String token : new String[] {"", " ", ONLINE_TOKEN}) {
            mockMvc.perform(get("/v1/payments/999999").header("X-Client-Token", token).header("X-Member-Id", "1"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        mockMvc.perform(get("/v1/payments/999999").with(TestCallers.as(TestCallers.terminal("T-01"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }

    @Test
    void blankConfiguredTokenMatchesNothing() {
        ClientAuthInterceptor interceptor =
                new ClientAuthInterceptor(new ClientProperties("   ", ""), JsonMapper.builder().build());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/payments/1");
        request.addHeader("X-Client-Token", "   ");
        request.addHeader("X-Member-Id", "1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }
}
