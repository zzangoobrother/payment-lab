package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true",
        "mockpg.admin.fault-injection-enabled=true"})
class CancellationInquiryControllerTest extends MockDatabaseTest {

    private static final Instant REQUESTED_AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final Instant AFTER_WINDOW = REQUESTED_AT.plus(WINDOW).plusNanos(1_000);

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    StoreHooks hooks;

    private ExecutorService executor;

    @BeforeEach
    void reset() throws Exception {
        executor = Executors.newFixedThreadPool(2);
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        setClock(REQUESTED_AT);
    }

    @AfterEach
    void shutdown() {
        executor.shutdownNow();
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    private String approve(String requestId, long amount) throws Exception {
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":%d,"authToken":"tok","requestedAt":"%s"}
                        """.formatted(requestId, amount, REQUESTED_AT))).andExpect(status().isOk());
        return jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?", String.class, requestId);
    }

    private MvcResult cancel(String cancelRequestId, String originalExtTxId, long amount) throws Exception {
        return mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"cancelRequestId":"%s","originalExtTxId":"%s","amount":%d,"requestedAt":"%s"}
                        """.formatted(cancelRequestId, originalExtTxId, amount, REQUESTED_AT))).andReturn();
    }

    /** 기한이 지난 requestedAt으로 POST해 NOT_PROCESSED 행을 만든다. */
    private void cancelAtPast(String cancelRequestId, String ext) throws Exception {
        mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON).content("""
                {"cancelRequestId":"%s","originalExtTxId":"%s","amount":1000,"requestedAt":"%s"}
                """.formatted(cancelRequestId, ext, REQUESTED_AT))).andExpect(status().isGone());
    }

    private MvcResult inquire(String cancelRequestId, String originalExtTxId) throws Exception {
        return mockMvc.perform(get("/v1/cancellations/{id}", cancelRequestId)
                .param("requestedAt", REQUESTED_AT.toString()).param("originalExtTxId", originalExtTxId))
                .andReturn();
    }

    private void fault(String originalExtTxId, String action) throws Exception {
        mockMvc.perform(post("/admin/cancellation-faults").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"originalExtTxId":"%s","action":"%s","delayMillis":0}
                        """.formatted(originalExtTxId, action))).andExpect(status().isNoContent());
    }

    private String rowStatus(String cancelRequestId) {
        return jdbcTemplate.queryForList(
                "SELECT status FROM mock_cancellation WHERE cancel_request_id = ?", String.class, cancelRequestId)
                .stream().findFirst().orElse(null);
    }

    private long rowCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_cancellation", Long.class);
    }

    private static String json(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    @Test
    void canceledRowIsReturnedWithAmount() throws Exception {
        String ext = approve("i1", 1200);
        cancel("ic1", ext, 1200);
        String cancelExt = jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = 'ic1'", String.class);

        MvcResult result = inquire("ic1", ext);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
        assertThat(json(result)).contains("\"status\":\"CANCELED\"", "\"amount\":1200", cancelExt);
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.cancelInquireCalls").value(1));
    }

    @Test
    void rejectedRowIsReturnedWithAmount() throws Exception {
        String ext = approve("i2", 1000);
        cancel("ic2", ext, 1001);

        MvcResult result = inquire("ic2", ext);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"REJECTED\"", "AMOUNT_EXCEEDED", "\"amount\":1001");
    }

    @Test
    void missingWithinWindowIsNotFoundAndWritesNothing() throws Exception {
        String ext = approve("i3", 1000);
        setClock(REQUESTED_AT.plus(WINDOW));

        MvcResult result = inquire("ic3", ext);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"NOT_FOUND\"");
        assertThat(rowCount()).isZero();
    }

    @Test
    void missingAfterWindowIsNotFoundFinalTombstone() throws Exception {
        String ext = approve("i4", 1000);
        setClock(AFTER_WINDOW);

        MvcResult result = inquire("ic4", ext);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"NOT_FOUND_FINAL\"");
        assertThat(rowStatus("ic4")).isEqualTo("NOT_PROCESSED");
        assertThat(cancel("ic4", ext, 1000).getResponse().getStatus()).isEqualTo(410);
        // POST가 만든 NOT_PROCESSED 행도 금액 없이 응답한다
        setClock(AFTER_WINDOW);
        cancelAtPast("ic4p", ext);
        mockMvc.perform(get("/v1/cancellations/ic4p").param("requestedAt", REQUESTED_AT.toString())
                .param("originalExtTxId", ext)).andExpect(jsonPath("$.status").value("NOT_FOUND_FINAL"))
                .andExpect(jsonPath("$.amount").doesNotExist());
        assertThat(inquire("ic4", ext).getResponse().getContentAsString()).contains("NOT_FOUND_FINAL");
    }

    @Test
    void postAfterInquiryCreatedRowsFollowsReplayRules() throws Exception {
        String ext = approve("i5", 1000);
        String other = approve("i5b", 1000);
        cancel("ic5c", ext, 1000);
        setClock(AFTER_WINDOW);
        inquire("ic5t", other);
        inquire("ic5x", ext);
        assertThat(rowStatus("ic5t")).isEqualTo("NOT_PROCESSED");
        assertThat(rowStatus("ic5x")).isEqualTo("CONFLICTED");

        MvcResult expired = cancel("ic5t", other, 1000);
        MvcResult conflicted = cancel("ic5x", ext, 1000);
        MvcResult differentOriginal = cancel("ic5t", ext, 1000);

        assertThat(expired.getResponse().getStatus()).isEqualTo(410);
        assertThat(conflicted.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(conflicted)).contains("ALREADY_CANCELED");
        assertThat(differentOriginal.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(differentOriginal)).contains("REQUEST_ID_CONFLICT");
        assertThat(rowStatus("ic5t")).isEqualTo("NOT_PROCESSED");
        assertThat(rowStatus("ic5x")).isEqualTo("CONFLICTED");
        assertThat(rowCount()).isEqualTo(3);
    }

    @Test
    void missingAfterWindowWithCanceledOriginalIsConflict() throws Exception {
        String ext = approve("i6", 1000);
        cancel("ic6a", ext, 1000);
        setClock(AFTER_WINDOW);

        MvcResult result = inquire("ic6b", ext);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"CONFLICT\"");
        assertThat(rowStatus("ic6b")).isEqualTo("CONFLICTED");
    }

    @Test
    void expiredUnrecordedCancelAfterPartialIsNotFoundFinal() throws Exception {
        String ext = approve("p5", 1000);
        assertThat(json(cancel("p5a", ext, 400))).contains("CANCELED");
        setClock(AFTER_WINDOW);

        MvcResult result = inquire("p5b", ext);

        assertThat(json(result)).contains("\"status\":\"NOT_FOUND_FINAL\"");
        assertThat(rowStatus("p5b")).isEqualTo("NOT_PROCESSED");
    }

    @Test
    void expiredUnrecordedCancelAfterFullIsConflict() throws Exception {
        String ext = approve("p6", 1000);
        assertThat(json(cancel("p6a", ext, 400))).contains("CANCELED");
        assertThat(json(cancel("p6b", ext, 600))).contains("CANCELED");
        setClock(AFTER_WINDOW);

        MvcResult result = inquire("p6c", ext);

        assertThat(json(result)).contains("\"status\":\"CONFLICT\"");
        assertThat(rowStatus("p6c")).isEqualTo("CONFLICTED");
    }

    @Test
    void conflictedRowIsConflict() throws Exception {
        String ext = approve("i7", 1000);
        cancel("ic7a", ext, 1000);
        assertThat(cancel("ic7b", ext, 1000).getResponse().getStatus()).isEqualTo(409);

        MvcResult result = inquire("ic7b", ext);

        assertThat(json(result)).contains("\"status\":\"CONFLICT\"");
        // POST가 만든 CONFLICTED 행도 조회 응답에는 금액이 없다
        mockMvc.perform(get("/v1/cancellations/ic7b").param("requestedAt", REQUESTED_AT.toString())
                .param("originalExtTxId", ext)).andExpect(jsonPath("$.amount").doesNotExist())
                .andExpect(jsonPath("$.cancelExtTxId").doesNotExist());
    }

    @Test
    void heldRowStaysPendingAfterWindow() throws Exception {
        String ext = approve("i8", 1000);
        fault(ext, "HOLD");
        assertThat(cancel("ic8", ext, 1000).getResponse().getStatus()).isEqualTo(202);
        setClock(AFTER_WINDOW);

        assertThat(json(inquire("ic8", ext))).contains("\"status\":\"PENDING\"");
        assertThat(rowStatus("ic8")).isEqualTo("PENDING");

        mockMvc.perform(post("/admin/cancellation-faults/release").contentType(MediaType.APPLICATION_JSON)
                .content("{\"cancelRequestId\":\"ic8\"}")).andExpect(status().isOk());
        assertThat(json(inquire("ic8", ext))).contains("\"status\":\"CANCELED\"");
    }

    @Test
    void originalMismatchIs400() throws Exception {
        String ext = approve("i9", 1000);
        String other = approve("i9b", 1000);
        cancel("ic9", ext, 1000);

        assertThat(inquire("ic9", other).getResponse().getStatus()).isEqualTo(400);
        // tombstone 행도 같은 규칙이다
        setClock(AFTER_WINDOW);
        inquire("ic9t", other);
        assertThat(inquire("ic9t", ext).getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void missingParametersAre400() throws Exception {
        String ext = approve("i10", 1000);
        String at = REQUESTED_AT.toString();
        mockMvc.perform(get("/v1/cancellations/ic10").param("originalExtTxId", ext)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic10").param("requestedAt", "").param("originalExtTxId", ext))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic10").param("requestedAt", "1766016000000")
                .param("originalExtTxId", ext)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic10").param("requestedAt", at)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic10").param("requestedAt", at).param("originalExtTxId", ""))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic10").param("requestedAt", at).param("originalExtTxId", " "))
                .andExpect(status().isBadRequest());
        assertThat(rowCount()).isZero();
    }

    @Test
    void headIs405() throws Exception {
        String ext = approve("i11", 1000);
        setClock(AFTER_WINDOW);

        mockMvc.perform(head("/v1/cancellations/ic11").param("requestedAt", REQUESTED_AT.toString())
                .param("originalExtTxId", ext)).andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "GET"));
        assertThat(rowCount()).isZero();
    }

    /** Y가 원거래 행(mock_authorization) 잠금을 X의 같은 레코드 잠금 때문에 기다리는 상태가 될 때까지 기다린다. */
    private void awaitInnodbLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String sql = """
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks req ON req.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                JOIN performance_schema.data_locks blk ON blk.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
                WHERE req.OBJECT_SCHEMA = DATABASE() AND req.OBJECT_NAME = 'mock_authorization'
                  AND blk.OBJECT_SCHEMA = req.OBJECT_SCHEMA AND blk.OBJECT_NAME = req.OBJECT_NAME
                  AND blk.INDEX_NAME <=> req.INDEX_NAME AND blk.LOCK_DATA <=> req.LOCK_DATA
                """;
        try (java.sql.Connection admin = adminConnection(); java.sql.Statement st = admin.createStatement()) {
            while (System.nanoTime() < deadline) {
                try (java.sql.ResultSet rs = st.executeQuery(sql)) {
                    rs.next();
                    if (rs.getLong(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(20);
            }
        }
        throw new AssertionError("5초 안에 mock_authorization 원거래 행의 InnoDB 잠금 대기가 관측되지 않았다");
    }

    @Test
    void tombstoneAndCancelOfOtherIdRaceIsConsistent() throws Exception {
        String ext = approve("i12", 1000);
        CountDownLatch xLocked = new CountDownLatch(1);
        CountDownLatch yAttempting = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            xLocked.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            return null;
        }).when(hooks).afterOriginalLocked(eq("icX"));
        doAnswer(invocation -> {
            yAttempting.countDown();
            return null;
        }).when(hooks).beforeOriginalLock(eq("icY"));
        // X의 요청 시각은 현재(기한 안), Y의 조회는 기한 뒤라 시계를 옮기지 않고 requestedAt을 과거로 준다
        setClock(AFTER_WINDOW);
        String freshAt = AFTER_WINDOW.toString();

        try {
            Future<MvcResult> x = executor.submit(() -> mockMvc.perform(post("/v1/cancellations")
                    .contentType(MediaType.APPLICATION_JSON).content("""
                            {"cancelRequestId":"icX","originalExtTxId":"%s","amount":1000,"requestedAt":"%s"}
                            """.formatted(ext, freshAt))).andReturn());
            assertThat(xLocked.await(5, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> y = executor.submit(() -> inquire("icY", ext));
            assertThat(yAttempting.await(5, TimeUnit.SECONDS)).isTrue();
            // Y가 실제로 InnoDB 행 잠금 대기에 들어간 것을 확인한 뒤에만 X를 풀어 준다
            awaitInnodbLockWait();
            assertThat(y.isDone()).isFalse();
            proceed.countDown();

            MvcResult xr = x.get(10, TimeUnit.SECONDS);
            MvcResult yr = y.get(10, TimeUnit.SECONDS);
            String xStatus = rowStatus("icX");
            String yBody = json(yr);
            assertThat(xr.getResponse().getStatus()).isEqualTo(200);
            assertThat(xStatus).isEqualTo("CANCELED");
            // X가 먼저 잠금을 쥐었으므로 Y는 X의 취소를 보고 CONFLICT가 된다
            assertThat(yBody).contains("\"status\":\"CONFLICT\"");
            assertThat(rowStatus("icY")).isEqualTo("CONFLICTED");
        } finally {
            proceed.countDown();
        }
    }

    @Test
    void sameIdCancelAndInquiryRaceIsConsistent() throws Exception {
        String ext = approve("i13", 1000);
        // 기한 경계(정확히 window)에서 POST가 판정 시각을 읽고 원거래 잠금을 쥔 채 멈춘다
        setClock(REQUESTED_AT.plus(WINDOW));
        CountDownLatch cancelLocked = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            cancelLocked.countDown();
            assertThat(proceed.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(hooks).afterOriginalLocked(eq("icZ"));

        try {
            Future<MvcResult> c = executor.submit(() -> mockMvc.perform(post("/v1/cancellations")
                    .contentType(MediaType.APPLICATION_JSON).content("""
                            {"cancelRequestId":"icZ","originalExtTxId":"%s","amount":1000,"requestedAt":"%s"}
                            """.formatted(ext, REQUESTED_AT))).andReturn());
            assertThat(cancelLocked.await(5, TimeUnit.SECONDS)).isTrue();
            // 시계를 1마이크로초 넘기면 같은 requestedAt의 조회는 기한 뒤가 되어 잠금 경로로 들어간다
            setClock(REQUESTED_AT.plus(WINDOW).plusNanos(1_000));
            Future<MvcResult> q = executor.submit(() -> inquire("icZ", ext));
            awaitInnodbLockWait();
            assertThat(q.isDone()).isFalse();
            proceed.countDown();

            MvcResult cr = c.get(10, TimeUnit.SECONDS);
            MvcResult qr = q.get(10, TimeUnit.SECONDS);
            // 먼저 들어간 취소 행이 두 응답을 모두 결정한다
            assertThat(cr.getResponse().getStatus()).isEqualTo(200);
            assertThat(qr.getResponse().getStatus()).isEqualTo(200);
            assertThat(json(cr)).contains("\"status\":\"CANCELED\"");
            assertThat(json(qr)).contains("\"status\":\"CANCELED\"");
            String cancelExt = jdbcTemplate.queryForObject(
                    "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = 'icZ'", String.class);
            assertThat(json(cr)).contains(cancelExt);
            assertThat(json(qr)).contains(cancelExt);
            assertThat(rowStatus("icZ")).isEqualTo("CANCELED");
            assertThat(rowCount()).isEqualTo(1);
        } finally {
            proceed.countDown();
        }
    }

    @Test
    void inquiryWinsRaceAgainstDelayedCancel() throws Exception {
        String ext = approve("i14", 1000);
        // 기한 안에서 시작한 POST가 잠금 직전에 멈추고, 그 사이 같은 id의 조회가 기한 뒤에 tombstone을 쓴다
        AtomicInteger beforeCalls = new AtomicInteger();
        AtomicInteger afterCalls = new AtomicInteger();
        CountDownLatch postAtLock = new CountDownLatch(1);
        CountDownLatch releasePost = new CountDownLatch(1);
        CountDownLatch inquiryLocked = new CountDownLatch(1);
        CountDownLatch releaseInquiry = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (beforeCalls.getAndIncrement() == 0) {
                postAtLock.countDown();
                assertThat(releasePost.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(hooks).beforeOriginalLock(eq("icW"));
        doAnswer(invocation -> {
            // POST는 잠금 전에 멈춰 있으므로 첫 호출은 조회의 것이다
            if (afterCalls.getAndIncrement() == 0) {
                inquiryLocked.countDown();
                assertThat(releaseInquiry.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(hooks).afterOriginalLocked(eq("icW"));

        try {
            Future<MvcResult> post = executor.submit(() -> cancel("icW", ext, 1000));
            assertThat(postAtLock.await(5, TimeUnit.SECONDS)).isTrue();
            setClock(AFTER_WINDOW);
            Future<MvcResult> inquiry = executor.submit(() -> inquire("icW", ext));
            assertThat(inquiryLocked.await(5, TimeUnit.SECONDS)).isTrue();
            releasePost.countDown();
            awaitInnodbLockWait();
            assertThat(post.isDone()).isFalse();
            releaseInquiry.countDown();

            MvcResult ir = inquiry.get(10, TimeUnit.SECONDS);
            MvcResult pr = post.get(10, TimeUnit.SECONDS);
            assertThat(ir.getResponse().getStatus()).isEqualTo(200);
            assertThat(json(ir)).contains("\"status\":\"NOT_FOUND_FINAL\"");
            assertThat(pr.getResponse().getStatus()).isEqualTo(410);
            assertThat(json(pr)).contains("CANCELLATION_WINDOW_EXPIRED");
            assertThat(rowStatus("icW")).isEqualTo("NOT_PROCESSED");
            assertThat(rowCount()).isEqualTo(1);
            mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.canceledCount").value(0));
        } finally {
            releasePost.countDown();
            releaseInquiry.countDown();
        }
    }

    @Test
    void repeatedQueryParametersAre400AndWriteNothing() throws Exception {
        approve("i15", 1000);
        // 합쳐진 값도 64자 이하가 되도록 짧은 원거래 ID로 바꾼다
        String ext = "E1";
        String other = "E2";
        jdbcTemplate.update("UPDATE mock_authorization SET ext_tx_id = ? WHERE request_id = 'i15'", ext);
        cancel("ic15a", ext, 1000);
        setClock(AFTER_WINDOW);
        String at = REQUESTED_AT.toString();
        long calls = inquireCalls();

        mockMvc.perform(get("/v1/cancellations/ic15").param("requestedAt", at)
                .param("originalExtTxId", ext, other)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic15").param("requestedAt", at)
                .param("originalExtTxId", ext, ext)).andExpect(status().isBadRequest());
        mockMvc.perform(get("/v1/cancellations/ic15").param("requestedAt", at, at)
                .param("originalExtTxId", ext)).andExpect(status().isBadRequest());

        assertThat(inquireCalls()).isEqualTo(calls);
        assertThat(rowStatus("ic15")).isNull();
        // 이어서 정상 조회하면 이미 취소된 원거래라 CONFLICT이고 CONFLICTED 행 하나만 남는다
        assertThat(json(inquire("ic15", ext))).contains("\"status\":\"CONFLICT\"");
        assertThat(rowStatus("ic15")).isEqualTo("CONFLICTED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mock_cancellation WHERE cancel_request_id = 'ic15'", Long.class)).isEqualTo(1);
    }

    private long inquireCalls() throws Exception {
        String body = mockMvc.perform(get("/admin/stats")).andReturn().getResponse().getContentAsString();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"cancelInquireCalls\":(\\d+)").matcher(body);
        assertThat(m.find()).isTrue();
        return Long.parseLong(m.group(1));
    }
}
