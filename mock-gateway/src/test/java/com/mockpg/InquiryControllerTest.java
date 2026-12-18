package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true"})
class InquiryControllerTest extends MockDatabaseTest {

    private static final Instant REQUESTED_AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final Instant DEADLINE = REQUESTED_AT.plus(Duration.ofMinutes(5));
    private static final long WAIT_SECONDS = 5;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    StoreHooks hooks;

    @BeforeEach
    void reset() throws Exception {
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    private MvcResult authorize(String requestId, long amount, String token, Instant requestedAt)
            throws Exception {
        return mockMvc.perform(post("/v1/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":%d,"authToken":"%s","requestedAt":"%s"}
                        """.formatted(requestId, amount, token, requestedAt))).andReturn();
    }

    private MvcResult inquire(String requestId, Instant requestedAt) throws Exception {
        return mockMvc.perform(get("/v1/authorizations/{id}", requestId)
                .param("requestedAt", requestedAt.toString())).andReturn();
    }

    private long rowCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_authorization", Long.class);
    }

    private String rowStatus(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM mock_authorization WHERE request_id = ?", String.class, requestId);
    }

    private static String json(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    @Test
    void approvedInquiryReturnsExtTxIdAndAmount() throws Exception {
        setClock(REQUESTED_AT);
        authorize("q-ok", 1200, "tok", REQUESTED_AT);
        String extTxId = jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM mock_authorization WHERE request_id = 'q-ok'", String.class);

        mockMvc.perform(get("/v1/authorizations/q-ok").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value("q-ok"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.extTxId").value(extTxId))
                .andExpect(jsonPath("$.amount").value(1200))
                .andExpect(jsonPath("$.declineCode").doesNotExist());
    }

    @Test
    void declinedInquiryReturnsDeclineCodeAndAmount() throws Exception {
        setClock(REQUESTED_AT);
        authorize("q-no", 900, "mock-decline", REQUESTED_AT);

        mockMvc.perform(get("/v1/authorizations/q-no").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DECLINED"))
                .andExpect(jsonPath("$.declineCode").value("CARD_DECLINED"))
                .andExpect(jsonPath("$.amount").value(900))
                .andExpect(jsonPath("$.extTxId").doesNotExist());
    }

    @Test
    void missingWithinWindowIsNotFoundAndWritesNothing() throws Exception {
        setClock(DEADLINE);

        mockMvc.perform(get("/v1/authorizations/q-none").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_FOUND"))
                .andExpect(jsonPath("$.amount").doesNotExist());

        assertThat(rowCount()).isZero();
    }

    @Test
    void missingAfterWindowIsNotFoundFinalAndBlocksAuthorize() throws Exception {
        setClock(DEADLINE.plus(Duration.ofNanos(1000)));

        mockMvc.perform(get("/v1/authorizations/q-late").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"))
                .andExpect(jsonPath("$.amount").doesNotExist());

        assertThat(rowStatus("q-late")).isEqualTo("NOT_PROCESSED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT amount FROM mock_authorization WHERE request_id = 'q-late'", Long.class)).isNull();
        // 확정 미처리가 된 requestId는 기한 안으로 시계를 돌려도 승인되지 않는다
        setClock(REQUESTED_AT);
        assertThat(authorize("q-late", 500, "tok", REQUESTED_AT).getResponse().getStatus()).isEqualTo(410);
    }

    @Test
    void notFoundFinalNeverCarriesAmountEvenWhenRowStoredOne() throws Exception {
        setClock(DEADLINE.plus(Duration.ofNanos(1000)));
        assertThat(authorize("q-amt", 700, "tok", REQUESTED_AT).getResponse().getStatus()).isEqualTo(410);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT amount FROM mock_authorization WHERE request_id = 'q-amt'", Long.class)).isEqualTo(700L);

        mockMvc.perform(get("/v1/authorizations/q-amt").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"))
                .andExpect(jsonPath("$.amount").doesNotExist())
                .andExpect(jsonPath("$.extTxId").doesNotExist())
                .andExpect(jsonPath("$.declineCode").doesNotExist());
    }

    @Test
    void windowBoundaryIsInclusive() throws Exception {
        setClock(DEADLINE);
        mockMvc.perform(get("/v1/authorizations/q-edge").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(jsonPath("$.status").value("NOT_FOUND"));

        setClock(DEADLINE.plus(Duration.ofNanos(1000)));
        mockMvc.perform(get("/v1/authorizations/q-edge2").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"));
    }

    /** 두 요청이 INSERT 직전에 멈추고, 재개 순서를 테스트가 정한다. */
    private static final class Gate {
        final CountDownLatch reached;
        final CountDownLatch release = new CountDownLatch(1);

        Gate(int arrivals) {
            this.reached = new CountDownLatch(arrivals);
        }
    }

    private void pauseAt(String requestId, String status, Gate gate) {
        doAnswer(invocation -> {
            gate.reached.countDown();
            if (!gate.release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("재개 신호 대기 시간 초과");
            }
            return null;
        }).when(hooks).beforeInsert(eq(requestId), eq(status));
    }

    private void runRace(String requestId, boolean approvalFirst) throws Exception {
        Gate approvalGate = new Gate(1);
        Gate inquiryGate = new Gate(1);
        pauseAt(requestId, "APPROVED", approvalGate);
        pauseAt(requestId, "NOT_PROCESSED", inquiryGate);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // 1) 시계 = 기한 시각: 승인이 기한 안 판정 뒤 beforeInsert(APPROVED)에서 멈춘다
            setClock(DEADLINE);
            Future<MvcResult> approval = executor.submit(() -> authorize(requestId, 3000, "tok", REQUESTED_AT));
            assertThat(approvalGate.reached.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            // 2) 시계 = 기한 + 1μs: 조회가 행 없음·기한 밖 판정 뒤 beforeInsert(NOT_PROCESSED)에서 멈춘다
            setClock(DEADLINE.plus(Duration.ofNanos(1000)));
            Future<MvcResult> inquiry = executor.submit(() -> inquire(requestId, REQUESTED_AT));
            assertThat(inquiryGate.reached.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            // 3) 먼저 재개한 쪽이 커밋하고, 나중 쪽은 중복 키 뒤 재조회로 답한다
            Gate first = approvalFirst ? approvalGate : inquiryGate;
            Gate second = approvalFirst ? inquiryGate : approvalGate;
            Future<MvcResult> firstResult = approvalFirst ? approval : inquiry;
            first.release.countDown();
            firstResult.get(WAIT_SECONDS, TimeUnit.SECONDS);
            second.release.countDown();

            MvcResult approvalResult = approval.get(WAIT_SECONDS, TimeUnit.SECONDS);
            MvcResult inquiryResult = inquiry.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(rowCount()).isEqualTo(1);
            if (approvalFirst) {
                String extTxId = jdbcTemplate.queryForObject(
                        "SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?", String.class, requestId);
                assertThat(approvalResult.getResponse().getStatus()).isEqualTo(200);
                jsonPath("$.status").value("APPROVED").match(approvalResult);
                jsonPath("$.extTxId").value(extTxId).match(approvalResult);
                assertThat(inquiryResult.getResponse().getStatus()).isEqualTo(200);
                jsonPath("$.requestId").value(requestId).match(inquiryResult);
                jsonPath("$.status").value("APPROVED").match(inquiryResult);
                jsonPath("$.extTxId").value(extTxId).match(inquiryResult);
                jsonPath("$.amount").value(3000).match(inquiryResult);
                jsonPath("$.declineCode").doesNotExist().match(inquiryResult);
                assertThat(rowStatus(requestId)).isEqualTo("APPROVED");
            } else {
                assertThat(approvalResult.getResponse().getStatus()).isEqualTo(410);
                jsonPath("$.code").value("AUTHORIZATION_WINDOW_EXPIRED").match(approvalResult);
                assertThat(inquiryResult.getResponse().getStatus()).isEqualTo(200);
                jsonPath("$.requestId").value(requestId).match(inquiryResult);
                jsonPath("$.status").value("NOT_FOUND_FINAL").match(inquiryResult);
                jsonPath("$.amount").doesNotExist().match(inquiryResult);
                jsonPath("$.extTxId").doesNotExist().match(inquiryResult);
                jsonPath("$.declineCode").doesNotExist().match(inquiryResult);
                assertThat(rowStatus(requestId)).isEqualTo("NOT_PROCESSED");
            }
        } finally {
            approvalGate.release.countDown();
            inquiryGate.release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void approvalRowWinsRace() throws Exception {
        runRace("q-race-a", true);
    }

    @Test
    void notProcessedRowWinsRace() throws Exception {
        runRace("q-race-n", false);
    }

    @Test
    void inquireCallsAreCounted() throws Exception {
        setClock(REQUESTED_AT);
        inquire("q-c1", REQUESTED_AT);
        inquire("q-c2", REQUESTED_AT);

        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.inquireCalls").value(2));
    }

    @Test
    void missingRequestedAtIs400() throws Exception {
        mockMvc.perform(get("/v1/authorizations/q-bad")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/authorizations/q-bad").param("requestedAt", "not-a-time"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.inquireCalls").value(0));
    }

    @Test
    void tooLongRequestIdIs400WithoutDatabaseAccess() throws Exception {
        String id = "a".repeat(AuthorizationStore.REQUEST_ID_MAX_LENGTH + 1);
        setClock(DEADLINE.plus(Duration.ofDays(1)));

        mockMvc.perform(get("/v1/authorizations/{id}", id).param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isBadRequest());

        assertThat(rowCount()).isZero();
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.inquireCalls").value(0));
    }

    private void assertRejectedWithoutSideEffects() throws Exception {
        assertThat(rowCount()).isZero();
        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.inquireCalls").value(0))
                .andExpect(jsonPath("$.authorizeCalls").value(0));
    }

    // M-1: ISO-8601 UTC 이외의 requestedAt은 저장소 호출 전에 400이어야 한다
    @ParameterizedTest
    @ValueSource(strings = {"0", "1766000000000", "Thu, 18 Dec 2025 00:00:00 GMT", "", "2026-13-45T00:00:00Z"})
    void inquiryRejectsNonIsoRequestedAt(String requestedAt) throws Exception {
        setClock(DEADLINE.plus(Duration.ofDays(1)));

        mockMvc.perform(get("/v1/authorizations/q-iso").param("requestedAt", requestedAt))
                .andExpect(status().isBadRequest());

        assertRejectedWithoutSideEffects();
    }

    @Test
    void inquiryRejectsMissingRequestedAtWithoutSideEffects() throws Exception {
        setClock(DEADLINE.plus(Duration.ofDays(1)));

        mockMvc.perform(get("/v1/authorizations/q-iso")).andExpect(status().isBadRequest());

        assertRejectedWithoutSideEffects();
    }

    @Test
    void inquiryAcceptsMicrosecondUtcAndKeepsBoundary() throws Exception {
        Instant micros = Instant.parse("2026-12-18T00:00:00.123456Z");
        setClock(micros.plus(Duration.ofMinutes(5)));
        mockMvc.perform(get("/v1/authorizations/q-us1").param("requestedAt", "2026-12-18T00:00:00.123456Z"))
                .andExpect(jsonPath("$.status").value("NOT_FOUND"));

        setClock(micros.plus(Duration.ofMinutes(5)).plus(Duration.ofNanos(1000)));
        mockMvc.perform(get("/v1/authorizations/q-us2").param("requestedAt", "2026-12-18T00:00:00.123456Z"))
                .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"));
    }

    // M-1(승인 API): 본문의 숫자 epoch·RFC 1123·빈 문자열도 저장 전에 400이어야 한다
    @ParameterizedTest
    @ValueSource(strings = {"0", "1766000000000", "\"Thu, 18 Dec 2025 00:00:00 GMT\"", "\"\"",
            "\"2026-13-45T00:00:00Z\""})
    void authorizeRejectsNonIsoRequestedAt(String requestedAtJson) throws Exception {
        setClock(DEADLINE.plus(Duration.ofDays(1)));

        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"q-post\",\"amount\":100,\"authToken\":\"tok\",\"requestedAt\":"
                        + requestedAtJson + "}"))
                .andExpect(status().isBadRequest());

        assertRejectedWithoutSideEffects();
    }

    // M-2
    @Test
    void headOnExpiredMissingRequestIsRejectedWithoutTombstone() throws Exception {
        setClock(DEADLINE.plus(Duration.ofDays(1)));

        mockMvc.perform(head("/v1/authorizations/q-head").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", org.hamcrest.Matchers.containsString("GET")));

        assertRejectedWithoutSideEffects();
    }

    @Test
    void getInquiryIsNotCacheable() throws Exception {
        setClock(REQUESTED_AT);
        mockMvc.perform(get("/v1/authorizations/q-cache").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    // L-2
    @Test
    void repeatedNotFoundFinalInquiriesKeepSingleTombstone() throws Exception {
        setClock(DEADLINE.plus(Duration.ofNanos(1000)));
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/v1/authorizations/q-rep").param("requestedAt", REQUESTED_AT.toString()))
                    .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"));
        }
        setClock(REQUESTED_AT);
        mockMvc.perform(get("/v1/authorizations/q-rep").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"));

        assertThat(rowCount()).isEqualTo(1);
        assertThat(rowStatus("q-rep")).isEqualTo("NOT_PROCESSED");
        assertThat(authorize("q-rep", 100, "tok", REQUESTED_AT).getResponse().getStatus()).isEqualTo(410);
    }

    @Test
    void approvedInquiryAfterWindowReturnsOriginalApproval() throws Exception {
        setClock(REQUESTED_AT);
        authorize("q-aft-ok", 1500, "tok", REQUESTED_AT);
        String extTxId = jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM mock_authorization WHERE request_id = 'q-aft-ok'", String.class);

        setClock(DEADLINE.plus(Duration.ofDays(1)));
        mockMvc.perform(get("/v1/authorizations/q-aft-ok").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.extTxId").value(extTxId))
                .andExpect(jsonPath("$.amount").value(1500));
    }

    @Test
    void declinedInquiryAfterWindowReturnsOriginalDecline() throws Exception {
        setClock(REQUESTED_AT);
        authorize("q-aft-no", 800, "mock-decline", REQUESTED_AT);

        setClock(DEADLINE.plus(Duration.ofDays(1)));
        mockMvc.perform(get("/v1/authorizations/q-aft-no").param("requestedAt", REQUESTED_AT.toString()))
                .andExpect(jsonPath("$.status").value("DECLINED"))
                .andExpect(jsonPath("$.declineCode").value("CARD_DECLINED"))
                .andExpect(jsonPath("$.amount").value(800));
    }

    // L-3
    @Test
    void concurrentExpiredInquiriesCreateSingleTombstone() throws Exception {
        String requestId = "q-conc";
        Gate gate = new Gate(2);
        pauseAt(requestId, "NOT_PROCESSED", gate);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            setClock(DEADLINE.plus(Duration.ofNanos(1000)));
            Future<MvcResult> first = executor.submit(() -> inquire(requestId, REQUESTED_AT));
            Future<MvcResult> second = executor.submit(() -> inquire(requestId, REQUESTED_AT));
            assertThat(gate.reached.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            gate.release.countDown();

            for (Future<MvcResult> future : java.util.List.of(first, second)) {
                MvcResult result = future.get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(200);
                jsonPath("$.status").value("NOT_FOUND_FINAL").match(result);
                jsonPath("$.amount").doesNotExist().match(result);
            }
            assertThat(rowCount()).isEqualTo(1);
            assertThat(rowStatus(requestId)).isEqualTo("NOT_PROCESSED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT amount FROM mock_authorization WHERE request_id = ?", Long.class, requestId)).isNull();
            mockMvc.perform(get("/admin/stats"))
                    .andExpect(jsonPath("$.inquireCalls").value(2))
                    .andExpect(jsonPath("$.authorizeCalls").value(0));
        } finally {
            gate.release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }
}
