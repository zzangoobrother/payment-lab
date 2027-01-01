package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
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
class CancellationControllerTest extends MockDatabaseTest {

    private static final Instant REQUESTED_AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);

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

    /** 원거래를 승인하고 결제사가 발급한 extTxId를 돌려준다. */
    private String approve(String requestId, long amount) throws Exception {
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":%d,"authToken":"tok","requestedAt":"%s"}
                        """.formatted(requestId, amount, REQUESTED_AT))).andExpect(status().isOk());
        return jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?", String.class, requestId);
    }

    private MvcResult cancel(String cancelRequestId, String originalExtTxId, long amount) throws Exception {
        return cancelAt(cancelRequestId, originalExtTxId, amount, REQUESTED_AT);
    }

    private MvcResult cancelAt(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt)
            throws Exception {
        return mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"cancelRequestId":"%s","originalExtTxId":"%s","amount":%d,"requestedAt":"%s"}
                        """.formatted(cancelRequestId, originalExtTxId, amount, requestedAt))).andReturn();
    }

    private void fault(String originalExtTxId, String action, long delayMillis) throws Exception {
        mockMvc.perform(post("/admin/cancellation-faults").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"originalExtTxId":"%s","action":"%s","delayMillis":%d}
                        """.formatted(originalExtTxId, action, delayMillis))).andExpect(status().isNoContent());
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
    void cancelApprovedOriginalReturnsCanceled() throws Exception {
        String ext = approve("o1", 1200);

        MvcResult result = cancel("c1", ext, 1200);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"CANCELED\"", "\"amount\":1200");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = 'c1'", String.class))
                .isNotBlank();
        assertThat(json(result)).contains(jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = 'c1'", String.class));
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.canceledCount").value(1));
    }

    @Test
    void sameCancelRequestIdReplaysStoredDecision() throws Exception {
        String ext = approve("o2", 500);

        MvcResult first = cancel("c2", ext, 500);
        MvcResult second = cancel("c2", ext, 500);

        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(second)).isEqualTo(json(first));
        assertThat(rowCount()).isEqualTo(1);
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.cancelCalls").value(2));
    }

    @Test
    void sameCancelRequestIdDifferentContentIs409() throws Exception {
        String ext = approve("o3", 500);
        String other = approve("o3b", 500);
        cancel("c3", ext, 500);

        MvcResult differentAmount = cancel("c3", ext, 400);
        MvcResult differentOriginal = cancel("c3", other, 500);

        assertThat(differentAmount.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(differentAmount)).contains("REQUEST_ID_CONFLICT");
        assertThat(differentOriginal.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(differentOriginal)).contains("REQUEST_ID_CONFLICT");
    }

    @Test
    void caseVariantOriginalIdIsNotFound() throws Exception {
        String ext = approve("o4", 300);
        String variant = ext.toLowerCase().equals(ext) ? ext.toUpperCase() : ext.toLowerCase();

        MvcResult result = cancel("c4", variant, 300);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("REJECTED", "ORIGINAL_NOT_APPROVED");
        // 변형 ID로는 원거래가 잠기거나 취소되지 않는다
        assertThat(cancel("c4-real", ext, 300).getResponse().getStatus()).isEqualTo(200);
        assertThat(rowStatus("c4-real")).isEqualTo("CANCELED");
    }

    @Test
    void caseVariantRetryAfterCancelDoesNotCancelTwice() throws Exception {
        String ext = approve("o5", 300);
        String variant = ext.toLowerCase().equals(ext) ? ext.toUpperCase() : ext.toLowerCase();
        assertThat(cancel("c5a", ext, 300).getResponse().getStatus()).isEqualTo(200);

        MvcResult retry = cancel("c5b", variant, 300);

        assertThat(json(retry)).contains("REJECTED");
        mockMvc.perform(get("/admin/stats")).andExpect(jsonPath("$.canceledCount").value(1));
    }

    @Test
    void unknownOriginalIsRejected() throws Exception {
        MvcResult result = cancel("c6", "A-unknown", 700);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"REJECTED\"", "ORIGINAL_NOT_APPROVED", "\"amount\":700");
    }

    @Test
    void cancelBeyondOriginalIsRejected() throws Exception {
        String ext = approve("o7", 1000);

        MvcResult result = cancel("c7", ext, 1001);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("REJECTED", "AMOUNT_EXCEEDED", "\"amount\":1001");
    }

    private String cancelExtTxId(String cancelRequestId) {
        return jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = ?", String.class,
                cancelRequestId);
    }

    @Test
    void partialCancelsAccumulateUpToOriginal() throws Exception {
        String ext = approve("p1", 1000);

        MvcResult first = cancel("p1a", ext, 400);
        MvcResult second = cancel("p1b", ext, 600);

        assertThat(json(first)).contains("\"status\":\"CANCELED\"", "\"amount\":400");
        assertThat(json(second)).contains("\"status\":\"CANCELED\"", "\"amount\":600");
        assertThat(cancelExtTxId("p1a")).isNotBlank().isNotEqualTo(cancelExtTxId("p1b"));
    }

    @Test
    void cancelBeyondRemainingIsConflict() throws Exception {
        String ext = approve("p2", 1000);
        assertThat(json(cancel("p2a", ext, 400))).contains("CANCELED");

        MvcResult beyond = cancel("p2b", ext, 700);

        assertThat(beyond.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(beyond)).contains("ALREADY_CANCELED");
        mockMvc.perform(get("/v1/cancellations/p2b").param("requestedAt", REQUESTED_AT.toString())
                .param("originalExtTxId", ext)).andExpect(jsonPath("$.status").value("CONFLICT"));
        assertThat(json(cancel("p2c", ext, 600))).contains("\"status\":\"CANCELED\"");
    }

    @Test
    void expiredCancelAfterPartialIsJudgedByRemaining() throws Exception {
        String ext = approve("p5", 1000);
        assertThat(json(cancel("p5a", ext, 400))).contains("CANCELED");
        setClock(REQUESTED_AT.plus(WINDOW).plusNanos(1_000));

        // 남은 600원 안이면 기한 초과(410), 남은 금액을 넘으면 이미 취소(409)다
        MvcResult within = cancel("p5b", ext, 600);
        MvcResult beyond = cancel("p5c", ext, 700);

        assertThat(within.getResponse().getStatus()).isEqualTo(410);
        assertThat(json(within)).contains("CANCELLATION_WINDOW_EXPIRED");
        assertThat(rowStatus("p5b")).isEqualTo("NOT_PROCESSED");
        assertThat(beyond.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(beyond)).contains("ALREADY_CANCELED");
        assertThat(rowStatus("p5c")).isEqualTo("CONFLICTED");
    }

    @Test
    void heldCancelDoesNotCountUntilReleased() throws Exception {
        String ext = approve("p3", 1000);
        fault(ext, "HOLD", 0);
        assertThat(cancel("p3a", ext, 400).getResponse().getStatus()).isEqualTo(202);

        // 멈춘 400원은 합에 넣지 않으므로 700원이 성공한다
        assertThat(json(cancel("p3b", ext, 700))).contains("\"status\":\"CANCELED\"");

        mockMvc.perform(post("/admin/cancellation-faults/release").contentType(MediaType.APPLICATION_JSON)
                .content("{\"cancelRequestId\":\"p3a\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFLICTED"));
        assertThat(rowStatus("p3a")).isEqualTo("CONFLICTED");
        assertThat(cancel("p3a", ext, 400).getResponse().getStatus()).isEqualTo(409);
    }

    @Test
    void concurrentPartialCancelsNeverExceedOriginal() throws Exception {
        String ext = approve("p4", 1000);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = java.util.stream.IntStream.range(0, 10)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        return cancel("p4-" + i, ext, 300);
                    }))
                    .toList();
            start.countDown();
            List<Integer> statuses = new java.util.ArrayList<>();
            for (Future<MvcResult> future : futures) {
                statuses.add(future.get(20, TimeUnit.SECONDS).getResponse().getStatus());
            }

            assertThat(statuses).filteredOn(s -> s == 200).hasSize(3);
            assertThat(statuses).filteredOn(s -> s == 409).hasSize(7);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM mock_cancellation WHERE status = 'CANCELED'", Long.class)).isEqualTo(3);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT SUM(amount) FROM mock_cancellation WHERE status = 'CANCELED'", Long.class)).isEqualTo(900);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void secondCancelOfCanceledOriginalIsConflictedRow() throws Exception {
        String ext = approve("o8", 1000);
        cancel("c8a", ext, 1000);

        MvcResult second = cancel("c8b", ext, 1000);
        MvcResult retry = cancel("c8b", ext, 1000);

        assertThat(second.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(second)).contains("ALREADY_CANCELED");
        assertThat(rowStatus("c8b")).isEqualTo("CONFLICTED");
        assertThat(retry.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(retry)).contains("ALREADY_CANCELED");
    }

    @Test
    void conflictIsCheckedBeforeWindow() throws Exception {
        String ext = approve("o9", 1000);
        cancel("c9a", ext, 1000);
        setClock(REQUESTED_AT.plus(WINDOW).plusNanos(1_000));

        MvcResult late = cancel("c9b", ext, 1000);

        assertThat(late.getResponse().getStatus()).isEqualTo(409);
        assertThat(rowStatus("c9b")).isEqualTo("CONFLICTED");
    }

    @Test
    void expiredCancelIs410AndRecordsNotProcessed() throws Exception {
        String ext = approve("o10", 1000);
        setClock(REQUESTED_AT.plus(WINDOW).plusNanos(1_000));

        MvcResult result = cancel("c10", ext, 1000);

        assertThat(result.getResponse().getStatus()).isEqualTo(410);
        assertThat(json(result)).contains("CANCELLATION_WINDOW_EXPIRED");
        assertThat(rowStatus("c10")).isEqualTo("NOT_PROCESSED");
        // 같은 id 재요청도 저장된 판정(410)이다
        assertThat(cancel("c10", ext, 1000).getResponse().getStatus()).isEqualTo(410);
    }

    @Test
    void exactlyAtWindowIsAccepted() throws Exception {
        String ext = approve("o11", 1000);
        setClock(REQUESTED_AT.plus(WINDOW));

        assertThat(cancel("c11", ext, 1000).getResponse().getStatus()).isEqualTo(200);
        assertThat(rowStatus("c11")).isEqualTo("CANCELED");
    }

    @Test
    void storedNullAmountRowsReplayTheirDecision() throws Exception {
        // 조회 경로(Task 2)가 만드는 amount NULL 행의 재생 규칙
        String ext = approve("o12", 1000);
        jdbcTemplate.update("""
                INSERT INTO mock_cancellation (cancel_request_id, original_ext_tx_id, status, requested_at,
                    created_at, updated_at) VALUES ('c12n', ?, 'NOT_PROCESSED', NOW(6), NOW(6), NOW(6)),
                    ('c12c', ?, 'CONFLICTED', NOW(6), NOW(6), NOW(6))
                """, ext, ext);

        assertThat(cancel("c12n", ext, 1000).getResponse().getStatus()).isEqualTo(410);
        assertThat(cancel("c12c", ext, 1000).getResponse().getStatus()).isEqualTo(409);
        assertThat(json(cancel("c12c", ext, 1000))).contains("ALREADY_CANCELED");
        assertThat(json(cancel("c12c", "A-other", 1000))).contains("REQUEST_ID_CONFLICT");
    }

    @Test
    void concurrentCancelsOfSameOriginalCanceledOnce() throws Exception {
        String ext = approve("o13", 1000);
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch secondAttempting = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstLocked.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            return null;
        }).when(hooks).afterOriginalLocked(eq("c13a"));
        doAnswer(invocation -> {
            secondAttempting.countDown();
            return null;
        }).when(hooks).beforeOriginalLock(eq("c13b"));

        try {
            Future<MvcResult> first = executor.submit(() -> cancel("c13a", ext, 1000));
            assertThat(firstLocked.await(5, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> second = executor.submit(() -> cancel("c13b", ext, 1000));
            // 두 번째 요청이 원거래 잠금 시도 지점에 도달했고, 첫 요청이 잠금을 쥔 동안 끝나지 않는다
            assertThat(secondAttempting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(rowStatus("c13a")).isNull();
            assertThat(second.isDone()).isFalse();
            proceed.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            assertThat(second.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(409);
            assertThat(rowStatus("c13a")).isEqualTo("CANCELED");
            assertThat(rowStatus("c13b")).isEqualTo("CONFLICTED");
        } finally {
            proceed.countDown();
        }
    }

    /** 같은 id의 두 요청을 겹쳐, 먼저 잠금을 잡은 쪽이 예약을 소비하고 나중 쪽은 그 판정을 재생하게 한다. */
    private List<MvcResult> overlapSameId(String cancelRequestId, String ext) throws Exception {
        AtomicBoolean firstCall = new AtomicBoolean(true);
        CountDownLatch firstAtLock = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (firstCall.getAndSet(false)) {
                firstAtLock.countDown();
                proceed.await(10, TimeUnit.SECONDS);
            }
            return null;
        }).when(hooks).beforeOriginalLock(eq(cancelRequestId));
        try {
            Future<MvcResult> a = executor.submit(() -> cancel(cancelRequestId, ext, 1000));
            assertThat(firstAtLock.await(5, TimeUnit.SECONDS)).isTrue();
            // 첫 요청이 잠금 직전에 멈춘 사이 두 번째 요청이 끝까지 처리된다
            MvcResult b = cancel(cancelRequestId, ext, 1000);
            proceed.countDown();
            return List.of(a.get(10, TimeUnit.SECONDS), b);
        } finally {
            proceed.countDown();
        }
    }

    @Test
    void overlappingSameIdRequestsApplyRejectFaultOnce() throws Exception {
        String ext = approve("o20", 1000);
        fault(ext, "REJECT", 0);

        List<MvcResult> results = overlapSameId("c20", ext);

        for (MvcResult r : results) {
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            assertThat(json(r)).contains("REJECTED", "TEST_REJECT");
        }
        assertThat(rowCount()).isEqualTo(1);
        // 예약은 한 번만 소비됐으므로 새 id는 정상 취소된다
        assertThat(json(cancel("c20-next", ext, 1000))).contains("CANCELED");
    }

    @Test
    void overlappingSameIdRequestsApplyHoldFaultOnce() throws Exception {
        String ext = approve("o21", 1000);
        fault(ext, "HOLD", 0);

        List<MvcResult> results = overlapSameId("c21", ext);

        for (MvcResult r : results) {
            assertThat(r.getResponse().getStatus()).isEqualTo(202);
        }
        assertThat(rowCount()).isEqualTo(1);
        assertThat(rowStatus("c21")).isEqualTo("PENDING");
        assertThat(json(cancel("c21-next", ext, 1000))).contains("CANCELED");
    }

    @Test
    void strictAmountValidation() throws Exception {
        String ext = approve("o22", 1000);
        List<String> amounts = List.of("1000.9", "\"1000\"", "true", "null", "[1000]", "99999999999999999999",
                "1000.0", "1e3");
        for (String amount : amounts) {
            assertThat(rawCancel("""
                    {"cancelRequestId":"c22","originalExtTxId":"%s","amount":%s,"requestedAt":"%s"}
                    """.formatted(ext, amount, REQUESTED_AT)).getResponse().getStatus())
                    .as("amount=%s", amount).isEqualTo(400);
        }
        // 중복 키는 값이 덮어써지기 전에 거부한다
        List<String> duplicates = List.of(
                """
                {"cancelRequestId":"c22","originalExtTxId":"%s","amount":999,"amount":1000,"requestedAt":"%s"}
                """,
                """
                {"cancelRequestId":"c22","cancelRequestId":"c22x","originalExtTxId":"%s","amount":1000,"requestedAt":"%s"}
                """,
                """
                {"cancelRequestId":"c22","originalExtTxId":"%s","amount":1000,"requestedAt":"%s","requestedAt":"%s"}
                """);
        for (String template : duplicates) {
            String body = template.contains("\"requestedAt\":\"%s\",\"requestedAt\"")
                    ? template.formatted(ext, REQUESTED_AT, REQUESTED_AT) : template.formatted(ext, REQUESTED_AT);
            assertThat(rawCancel(body).getResponse().getStatus()).as(body).isEqualTo(400);
        }
        assertThat(rawCancel("not json").getResponse().getStatus()).isEqualTo(400);
        assertThat(rawCancel("""
                {"cancelRequestId":1,"originalExtTxId":"%s","amount":1000,"requestedAt":"%s"}
                """.formatted(ext, REQUESTED_AT)).getResponse().getStatus()).isEqualTo(400);
        assertThat(rowCount()).isZero();
        // 정상 정수 요청은 그대로 성공한다
        assertThat(cancel("c22", ext, 1000).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void faultArmingValidatesInput() throws Exception {
        String ext = approve("o23", 1000);
        assertThat(armStatus(ext, "DELAY_AFTER_SAVE", 60_000)).isEqualTo(204);
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        assertThat(armStatus(ext, "DELAY_AFTER_SAVE", 60_001)).isEqualTo(400);
        assertThat(armStatus(ext, "DELAY_AFTER_SAVE", -1)).isEqualTo(400);
        assertThat(armStatus("a".repeat(64), "REJECT", 0)).isEqualTo(204);
        assertThat(armStatus("a".repeat(65), "REJECT", 0)).isEqualTo(400);
        assertThat(armStatus(ext, "UNKNOWN", 0)).isEqualTo(400);
    }

    private int armStatus(String originalExtTxId, String action, long delayMillis) throws Exception {
        return mockMvc.perform(post("/admin/cancellation-faults").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"originalExtTxId":"%s","action":"%s","delayMillis":%d}
                        """.formatted(originalExtTxId, action, delayMillis))).andReturn().getResponse().getStatus();
    }

    private MvcResult rawCancel(String body) throws Exception {
        return mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
    }

    @Test
    void faultRejectStoresRejected() throws Exception {
        String ext = approve("o14", 1000);
        fault(ext, "REJECT", 0);

        MvcResult rejected = cancel("c14a", ext, 1000);
        MvcResult next = cancel("c14b", ext, 1000);

        assertThat(rejected.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(rejected)).contains("REJECTED", "TEST_REJECT", "\"amount\":1000");
        assertThat(rowStatus("c14a")).isEqualTo("REJECTED");
        // 예약은 한 번 소비되고 다음 id는 정상 처리된다
        assertThat(json(next)).contains("CANCELED");
    }

    @Test
    void faultHoldStoresPendingRow() throws Exception {
        String ext = approve("o15", 1000);
        fault(ext, "HOLD", 0);

        MvcResult held = cancel("c15", ext, 1000);
        MvcResult again = cancel("c15", ext, 1000);

        assertThat(held.getResponse().getStatus()).isEqualTo(202);
        assertThat(json(held)).contains("PENDING");
        assertThat(rowStatus("c15")).isEqualTo("PENDING");
        assertThat(again.getResponse().getStatus()).isEqualTo(202);

        mockMvc.perform(post("/admin/cancellation-faults/release").contentType(MediaType.APPLICATION_JSON)
                .content("{\"cancelRequestId\":\"c15\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELED"));
        assertThat(rowStatus("c15")).isEqualTo("CANCELED");
        assertThat(json(cancel("c15", ext, 1000))).contains("CANCELED");
    }

    @Test
    void faultDelayAfterSaveDelaysResponse() throws Exception {
        String ext = approve("o16", 1000);
        fault(ext, "DELAY_AFTER_SAVE", 1500);

        long start = System.nanoTime();
        Future<MvcResult> future = executor.submit(() -> cancel("c16", ext, 1000));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (rowStatus("c16") == null && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        // 응답은 아직 지연 중이지만 행은 이미 커밋돼 있다
        assertThat(rowStatus("c16")).isEqualTo("CANCELED");
        assertThat(future.isDone()).isFalse();

        MvcResult result = future.get(10, TimeUnit.SECONDS);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(1500));
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void faultDropBeforeSaveWritesNothing() throws Exception {
        String ext = approve("o17", 1000);
        fault(ext, "DROP_BEFORE_SAVE", 0);

        assertThat(cancel("c17", ext, 1000).getResponse().getStatus()).isEqualTo(503);
        assertThat(rowCount()).isZero();
    }

    @Test
    void faultIsNotConsumedByReplayOfExistingRow() throws Exception {
        String ext = approve("o18", 1000);
        // 승인 금액을 넘는 요청으로 c18을 REJECTED(AMOUNT_EXCEEDED)로 확정한다(원거래는 취소되지 않음)
        assertThat(json(cancel("c18", ext, 1001))).contains("AMOUNT_EXCEEDED");
        fault(ext, "REJECT", 0);

        // 같은 id 재요청은 예약을 소비하지 않고 저장된 판정을 돌려준다
        assertThat(json(cancel("c18", ext, 1001))).contains("AMOUNT_EXCEEDED");
        // 새 id가 예약을 소비한다
        assertThat(json(cancel("c18b", ext, 1000))).contains("TEST_REJECT");
        assertThat(json(cancel("c18c", ext, 1000))).contains("CANCELED");
    }

    @Test
    void invalidRequestsAre400() throws Exception {
        String ext = approve("o19", 1000);
        assertThat(cancelAt("c19", ext, 0, REQUESTED_AT).getResponse().getStatus()).isEqualTo(400);
        assertThat(cancel("", ext, 1000).getResponse().getStatus()).isEqualTo(400);
        assertThat(mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"cancelRequestId\":\"c19\",\"originalExtTxId\":\"" + ext
                        + "\",\"amount\":1000,\"requestedAt\":\"nope\"}")).andReturn().getResponse().getStatus())
                .isEqualTo(400);
        assertThat(rowCount()).isZero();
    }
}
