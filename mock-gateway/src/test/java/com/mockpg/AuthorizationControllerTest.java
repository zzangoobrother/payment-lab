package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
class AuthorizationControllerTest {

    @Autowired
    MockMvc mockMvc;

    @BeforeEach
    void reset() throws Exception {
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
    }

    private MvcResult authorize(String requestId, long amount, String token) throws Exception {
        String body = """
                {"requestId":"%s","amount":%d,"authToken":"%s"}
                """.formatted(requestId, amount, token);
        return mockMvc.perform(post("/v1/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)).andReturn();
    }

    @Test
    void approvesAndIssuesExtTxId() throws Exception {
        String body = """
                {"requestId":"r-1","amount":1000,"authToken":"tok"}
                """;
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value("r-1"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.extTxId").value("A-000001"))
                .andExpect(jsonPath("$.declineCode").doesNotExist());
    }

    @Test
    void declinesMockDeclineToken() throws Exception {
        String body = """
                {"requestId":"r-2","amount":1000,"authToken":"mock-decline"}
                """;
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DECLINED"))
                .andExpect(jsonPath("$.declineCode").value("CARD_DECLINED"))
                .andExpect(jsonPath("$.extTxId").doesNotExist());
    }

    @Test
    void sameRequestIdReturnsSameResult() throws Exception {
        String first = authorize("r-3", 500, "tok").getResponse().getContentAsString();
        String second = authorize("r-3", 500, "tok").getResponse().getContentAsString();
        assertThat(second).isEqualTo(first);

        mockMvc.perform(get("/admin/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizeCalls").value(2))
                .andExpect(jsonPath("$.approvedCount").value(1));
    }

    @Test
    void sameRequestIdDifferentAmountIs409() throws Exception {
        authorize("r-4", 500, "tok");
        String body = """
                {"requestId":"r-4","amount":700,"authToken":"tok"}
                """;
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_ID_CONFLICT"));
    }

    @Test
    void rejectsNonPositiveAmount() throws Exception {
        String body = """
                {"requestId":"r-5","amount":0,"authToken":"tok"}
                """;
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void concurrentSameRequestIdApprovesOnce() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                String json = authorize("r-6", 900, "tok").getResponse().getContentAsString();
                return json.replaceAll(".*\"extTxId\":\"([^\"]+)\".*", "$1");
            }));
        }
        ready.await();
        go.countDown();
        Set<String> extTxIds = ConcurrentHashMap.newKeySet();
        for (Future<String> f : futures) {
            extTxIds.add(f.get());
        }
        pool.shutdown();

        assertThat(extTxIds).hasSize(1);
        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.authorizeCalls").value(threads))
                .andExpect(jsonPath("$.approvedCount").value(1));
    }

    @Test
    void delayTokenStoresApprovalBeforeResponding() throws Exception {
        long start = System.nanoTime();
        MvcResult result = authorize("r-7", 300, "mock-delay-300");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMs).isGreaterThanOrEqualTo(300);
        assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"APPROVED\"");
        // 응답 지연과 무관하게 승인은 이미 저장되어 있다
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.approvedCount").value(1));
    }

    @Test
    void resetClearsState() throws Exception {
        authorize("r-8", 100, "tok");
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());

        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.authorizeCalls").value(0))
                .andExpect(jsonPath("$.approvedCount").value(0));

        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"r-8\",\"amount\":100,\"authToken\":\"tok\"}"))
                .andExpect(jsonPath("$.extTxId").value("A-000001"));
    }
}
