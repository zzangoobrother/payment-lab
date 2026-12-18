package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true"})
class AuthorizationControllerTest extends MockDatabaseTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    MockClock mockClock;

    @BeforeEach
    void reset() throws Exception {
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
    }

    private static String body(String requestId, long amount, String token, Instant requestedAt) {
        return """
                {"requestId":"%s","amount":%d,"authToken":"%s","requestedAt":"%s"}
                """.formatted(requestId, amount, token, requestedAt);
    }

    private MvcResult authorize(String requestId, long amount, String token) throws Exception {
        return authorizeAt(requestId, amount, token, Instant.now());
    }

    private MvcResult authorizeAt(String requestId, long amount, String token, Instant requestedAt)
            throws Exception {
        return mockMvc.perform(post("/v1/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(requestId, amount, token, requestedAt))).andReturn();
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    private String rowStatus(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM mock_authorization WHERE request_id = ?", String.class, requestId);
    }

    private AuthorizationStore newStore() {
        return new AuthorizationStore(jdbcTemplate, mockClock, new StoreHooks(), "A", Duration.ofMinutes(5));
    }

    @Test
    void approvalIsPersistedAndSurvivesNewStoreInstance() {
        AuthorizationStore first = newStore();
        var approved = (AuthorizationStore.Recorded) first.authorize("r-p", 100, "tok", Instant.now());
        AuthorizationStore second = newStore();
        var again = (AuthorizationStore.Recorded) second.authorize("r-p", 100, "tok", Instant.now());

        assertThat(again.result().extTxId()).isEqualTo(approved.result().extTxId());
        assertThat(first.authorizeCalls()).isEqualTo(1);
        assertThat(second.authorizeCalls()).isEqualTo(1);
        assertThat(rowStatus("r-p")).isEqualTo("APPROVED");
    }

    @Test
    void expiredRequestIsRejectedWith410AndRecordsNotProcessed() throws Exception {
        Instant requestedAt = Instant.parse("2026-12-18T00:00:00Z");
        setClock(requestedAt.plus(Duration.ofMinutes(5)).plus(Duration.ofNanos(1000)));

        assertThat(authorizeAt("r-x", 700, "tok", requestedAt).getResponse().getStatus()).isEqualTo(410);
        MvcResult result = authorizeAt("r-x", 700, "tok", requestedAt);

        assertThat(result.getResponse().getStatus()).isEqualTo(410);
        assertThat(result.getResponse().getContentAsString()).contains("AUTHORIZATION_WINDOW_EXPIRED");
        assertThat(rowStatus("r-x")).isEqualTo("NOT_PROCESSED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT amount FROM mock_authorization WHERE request_id = 'r-x'", Long.class)).isEqualTo(700L);
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.approvedCount").value(0));
    }

    @Test
    void exactlyAtWindowIsAccepted() throws Exception {
        Instant requestedAt = Instant.parse("2026-12-18T00:00:00Z");
        setClock(requestedAt.plus(Duration.ofMinutes(5)));

        MvcResult result = authorizeAt("r-e", 700, "tok", requestedAt);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("APPROVED");
    }

    @Test
    void notProcessedRowBlocksLaterAuthorization() throws Exception {
        Instant old = Instant.parse("2026-12-18T00:00:00Z");
        setClock(old.plus(Duration.ofMinutes(10)));
        assertThat(authorizeAt("r-b", 700, "tok", old).getResponse().getStatus()).isEqualTo(410);

        MvcResult retry = authorizeAt("r-b", 700, "tok", old.plus(Duration.ofMinutes(9)));

        assertThat(retry.getResponse().getStatus()).isEqualTo(410);
        assertThat(rowStatus("r-b")).isEqualTo("NOT_PROCESSED");
    }

    @Test
    void notProcessedRowWithNullAmountIs410EvenInsideWindow() throws Exception {
        insertNotProcessed("r-n", null);

        MvcResult result = authorize("r-n", 700, "tok");

        assertThat(result.getResponse().getStatus()).isEqualTo(410);
        assertThat(rowStatus("r-n")).isEqualTo("NOT_PROCESSED");
    }

    @Test
    void notProcessedRowWithDifferentAmountIs410() throws Exception {
        insertNotProcessed("r-d", 500L);

        assertThat(authorize("r-d", 700, "tok").getResponse().getStatus()).isEqualTo(410);
    }

    private void insertNotProcessed(String requestId, Long amount) {
        jdbcTemplate.update("""
                INSERT INTO mock_authorization (request_id, status, amount, requested_at, created_at)
                VALUES (?, 'NOT_PROCESSED', ?, NOW(6), NOW(6))
                """, requestId, amount);
    }

    @Test
    void sameRequestRetriedAfterWindowReturnsStoredApproval() throws Exception {
        Instant requestedAt = Instant.parse("2026-12-18T00:00:00Z");
        setClock(requestedAt.plus(Duration.ofMinutes(1)));
        MvcResult first = authorizeAt("r-s", 500, "tok", requestedAt);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);

        // 기한(5분)을 훌쩍 넘긴 뒤 같은 requestedAt으로 재요청해도 저장된 승인이 그대로 돌아온다
        setClock(requestedAt.plus(Duration.ofMinutes(11)));
        MvcResult second = authorizeAt("r-s", 500, "tok", requestedAt);

        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.approvedCount").value(1));
    }

    @Test
    void createdAtEqualsDecisionTimeEvenIfClockMovesAfterDecision() {
        Instant requestedAt = Instant.parse("2026-12-18T00:00:00Z");
        Instant decisionTime = requestedAt.plus(Duration.ofMinutes(4));
        mockClock.fix(decisionTime);
        StoreHooks movingHooks = new StoreHooks() {
            @Override
            public void beforeInsert(String requestId, String status) {
                mockClock.fix(requestedAt.plus(Duration.ofMinutes(30)));
            }
        };
        AuthorizationStore store = new AuthorizationStore(
                jdbcTemplate, mockClock, movingHooks, "A", Duration.ofMinutes(5));

        var decision = store.authorize("r-ca", 100, "tok", requestedAt);

        assertThat(decision).isInstanceOf(AuthorizationStore.Recorded.class);
        java.sql.Timestamp createdAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM mock_authorization WHERE request_id = 'r-ca'", java.sql.Timestamp.class);
        assertThat(createdAt.toLocalDateTime())
                .isEqualTo(java.time.LocalDateTime.ofInstant(decisionTime, java.time.ZoneOffset.UTC));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT requested_at FROM mock_authorization WHERE request_id = 'r-ca'", java.sql.Timestamp.class)
                .toLocalDateTime())
                .isEqualTo(java.time.LocalDateTime.ofInstant(requestedAt, java.time.ZoneOffset.UTC));
    }

    @Test
    void requestIdOfMaxLengthIsAccepted() throws Exception {
        String id = "a".repeat(AuthorizationStore.REQUEST_ID_MAX_LENGTH);
        assertThat(authorize(id, 100, "tok").getResponse().getStatus()).isEqualTo(200);
        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void requestIdOverMaxLengthIs400WithoutRow() throws Exception {
        String id = "a".repeat(AuthorizationStore.REQUEST_ID_MAX_LENGTH + 1);
        assertThat(authorize(id, 100, "tok").getResponse().getStatus()).isEqualTo(400);
        assertThat(rowCount()).isZero();
    }

    @Test
    void missingRequestedAtIs400WithoutRow() throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"r-m\",\"amount\":100,\"authToken\":\"tok\"}")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(rowCount()).isZero();
    }

    @Test
    void malformedRequestedAtIs400WithoutRow() throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"r-f\",\"amount\":100,\"authToken\":\"tok\",\"requestedAt\":\"not-a-time\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(rowCount()).isZero();
    }

    private long rowCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_authorization", Long.class);
    }

    @Test
    void approvesAndIssuesExtTxId() throws Exception {
        String body = """
                {"requestId":"r-1","amount":1000,"authToken":"tok","requestedAt":"%s"}
                """.formatted(Instant.now());
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value("r-1"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.extTxId").value(matchesPattern("A-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
                .andExpect(jsonPath("$.declineCode").doesNotExist());
    }

    @Test
    void declinesMockDeclineToken() throws Exception {
        String body = """
                {"requestId":"r-2","amount":1000,"authToken":"mock-decline","requestedAt":"%s"}
                """.formatted(Instant.now());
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
                {"requestId":"r-4","amount":700,"authToken":"tok","requestedAt":"%s"}
                """.formatted(Instant.now());
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_ID_CONFLICT"));
    }

    @Test
    void rejectsNonPositiveAmount() throws Exception {
        String body = """
                {"requestId":"r-5","amount":0,"authToken":"tok","requestedAt":"%s"}
                """.formatted(Instant.now());
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void concurrentSameRequestIdApprovesOnce() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return authorize("r-6", 900, "tok");
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).as("모든 스레드가 준비되어야 한다").isTrue();
            go.countDown();
            Set<String> extTxIds = new HashSet<>();
            for (Future<MvcResult> f : futures) {
                MvcResult result = f.get(15, TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(200);
                String extTxId = result.getResponse().getContentAsString()
                        .replaceAll(".*\"extTxId\":\"([^\"]+)\".*", "$1");
                assertThat(extTxId).matches("A-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
                extTxIds.add(extTxId);
            }
            assertThat(extTxIds).hasSize(1);
        } finally {
            go.countDown();
            pool.shutdownNow();
        }

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mock_authorization WHERE status = 'APPROVED'", Long.class)).isEqualTo(1L);
        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.authorizeCalls").value(threads))
                .andExpect(jsonPath("$.approvedCount").value(1));
    }

    @Test
    void delayTokenStoresApprovalBeforeResponding() throws Exception {
        long delayMs = 1000;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            long start = System.nanoTime();
            Future<MvcResult> delayed = pool.submit(() -> authorize("r-7", 300, "mock-delay-" + delayMs));

            // 지연 응답이 아직 sleep 중인 동안 승인이 이미 저장되어 있어야 한다 (폴링 상한은 지연 시간보다 충분히 짧게)
            long pollDeadline = System.nanoTime() + 500_000_000L;
            long approvedCount = 0;
            while (approvedCount != 1 && System.nanoTime() < pollDeadline) {
                String stats = mockMvc.perform(get("/admin/stats")).andReturn().getResponse().getContentAsString();
                approvedCount = Long.parseLong(stats.replaceAll(".*\"approvedCount\":(\\d+).*", "$1"));
                if (approvedCount != 1) {
                    Thread.sleep(10);
                }
            }
            assertThat(approvedCount).as("sleep 중에 승인이 저장되어 있어야 한다").isEqualTo(1);
            assertThat(delayed.isDone()).as("이 시점에 지연 응답은 아직 돌아오지 않았어야 한다").isFalse();

            MvcResult result = delayed.get();
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(elapsedMs).isGreaterThanOrEqualTo(delayMs);
            assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"APPROVED\"");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resetClearsState() throws Exception {
        String first = authorize("r-8", 100, "tok").getResponse().getContentAsString();
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());

        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.authorizeCalls").value(0))
                .andExpect(jsonPath("$.approvedCount").value(0));

        MvcResult second = authorize("r-8", 100, "tok");
        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getContentAsString()).contains("APPROVED").isNotEqualTo(first);
    }

    @Test
    void freshStoreIssuesDifferentTransactionId() {
        var first = newStore().authorize("r-1", 100, "tok", Instant.now());
        var second = newStore().authorize("r-2", 100, "tok", Instant.now());
        assertThat(((AuthorizationStore.Recorded) second).result().extTxId())
                .isNotNull().isNotEqualTo(((AuthorizationStore.Recorded) first).result().extTxId());
    }

    @Test
    void requestMasksAuthToken() {
        var request = new AuthorizationController.AuthorizationRequest("r-1", 100, "secret-token", Instant.now().toString());
        assertThat(request.toString()).contains("****").doesNotContain("secret-token");
    }
}
