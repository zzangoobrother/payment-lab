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
import java.time.LocalDate;
import java.util.List;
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

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true"})
class AcquisitionControllerTest extends MockDatabaseTest {

    /** 2026-12-18 09:00 KST */
    private static final Instant REQUESTED_AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final LocalDate D = LocalDate.parse("2026-12-18");

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    MockBusinessDays businessDays;

    @Autowired
    MockClock clock;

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

    private String cancel(String cancelRequestId, String originalExtTxId, long amount) throws Exception {
        mockMvc.perform(post("/v1/cancellations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"cancelRequestId":"%s","originalExtTxId":"%s","amount":%d,"requestedAt":"%s"}
                        """.formatted(cancelRequestId, originalExtTxId, amount, REQUESTED_AT)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELED"));
        return jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = ?", String.class,
                cancelRequestId);
    }

    private static String body(String requestId, String kind, String original, String cancelExtTxId, long amount,
            String merchantId, String businessDate) {
        return """
                {"requestId":"%s","kind":"%s","originalExtTxId":"%s","cancelExtTxId":%s,"amount":%d,\
                "merchantId":"%s","businessDate":"%s"}
                """.formatted(requestId, kind, original,
                cancelExtTxId == null ? "null" : "\"" + cancelExtTxId + "\"", amount, merchantId, businessDate);
    }

    private MvcResult send(String body) throws Exception {
        return mockMvc.perform(post("/v1/acquisitions").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
    }

    private MvcResult purchase(String requestId, String original, long amount) throws Exception {
        return send(body(requestId, "PURCHASE", original, null, amount, "M001", D.toString()));
    }

    private MvcResult refund(String requestId, String original, String cancelExtTxId, long amount) throws Exception {
        return send(body(requestId, "REFUND", original, cancelExtTxId, amount, "M001", D.toString()));
    }

    private static String json(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static void assertAccepted(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"ACCEPTED\"", "\"rejectCode\":null");
    }

    private static void assertRejected(MvcResult result, String rejectCode) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(result)).contains("\"status\":\"REJECTED\"", "\"rejectCode\":\"" + rejectCode + "\"",
                "\"acquisitionDate\":null");
    }

    private String column(String column, String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT CAST(" + column + " AS CHAR) FROM mock_acquisition WHERE request_id = ?", String.class,
                requestId);
    }

    private long rowCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_acquisition", Long.class);
    }

    @Test
    void purchaseOfApprovedAuthorizationIsAccepted() throws Exception {
        String ext = approve("o1", 1200);

        MvcResult result = purchase("ACQ-1", ext, 1200);

        assertAccepted(result);
        assertThat(json(result)).contains("\"requestId\":\"ACQ-1\"", "\"acquisitionDate\":\"2026-12-18\"");
        assertThat(rowCount()).isEqualTo(1);
        assertThat(column("result_status", "ACQ-1")).isEqualTo("ACQUIRED");
        assertThat(column("external_acquisition_id", "ACQ-1")).startsWith("A-ACQ-");
        assertThat(column("merchant_id", "ACQ-1")).isEqualTo("M001");
        assertThat(column("accepted_at", "ACQ-1")).isEqualTo("2026-12-18 00:00:00.000000");
    }

    @Test
    void purchaseRejectCodes() throws Exception {
        String canceled = approve("o2", 1000);
        cancel("c2", canceled, 1000);
        String ext = approve("o3", 1000);

        assertRejected(purchase("ACQ-2", canceled, 1000), "ALREADY_CANCELED");
        // 취소 판정이 금액 판정보다 먼저다
        assertRejected(purchase("ACQ-2b", canceled, 999), "ALREADY_CANCELED");
        assertRejected(purchase("ACQ-3", "A-unknown", 1000), "ORIGINAL_NOT_FOUND");
        String variant = ext.toLowerCase().equals(ext) ? ext.toUpperCase() : ext.toLowerCase();
        assertRejected(purchase("ACQ-3b", variant, 1000), "ORIGINAL_NOT_FOUND");
        assertRejected(purchase("ACQ-4", ext, 999), "AMOUNT_MISMATCH");
        assertAccepted(purchase("ACQ-5", ext, 1000));
        assertRejected(purchase("ACQ-6", ext, 1000), "ALREADY_ACQUIRED");
        // 금액 판정이 중복 판정보다 먼저다
        assertRejected(purchase("ACQ-7", ext, 999), "AMOUNT_MISMATCH");
        assertThat(column("result_status", "ACQ-6")).isNull();
        assertThat(column("external_acquisition_id", "ACQ-6")).isNull();
        assertThat(column("acquisition_date", "ACQ-6")).isNull();
    }

    @Test
    void refundAcceptedOnlyForCanceledCancellationOfSameOriginal() throws Exception {
        String ext = approve("o8", 1000);
        String other = approve("o9", 1000);
        assertAccepted(purchase("ACQ-8", ext, 1000));
        String cancelId = cancel("c8", ext, 1000);
        String otherCancelId = cancel("c9", other, 1000);

        // other는 매입된 적이 없다
        assertRejected(refund("R-1", other, otherCancelId, 1000), "PURCHASE_NOT_FOUND");
        assertRejected(refund("R-2", ext, otherCancelId, 1000), "CANCEL_NOT_FOUND");
        assertRejected(refund("R-3", ext, "A-C-unknown", 1000), "CANCEL_NOT_FOUND");
        // 대소문자를 바꾼 취소 ID로 같은 취소를 두 번 환불할 수 없다
        String variant = cancelId.toLowerCase().equals(cancelId) ? cancelId.toUpperCase() : cancelId.toLowerCase();
        assertRejected(refund("R-4", ext, variant, 1000), "CANCEL_NOT_FOUND");
        assertRejected(refund("R-5", ext, cancelId, 999), "AMOUNT_MISMATCH");
        MvcResult accepted = refund("R-6", ext, cancelId, 1000);
        assertAccepted(accepted);
        assertThat(column("result_status", "R-6")).isEqualTo("ACQUIRED");
        assertThat(column("cancel_ext_tx_id", "R-6")).isEqualTo(cancelId);
        assertRejected(refund("R-7", ext, cancelId, 1000), "ALREADY_REFUNDED");
    }

    @Test
    void purchaseAfterPartialCancelIsAccepted() throws Exception {
        String partial = approve("p7", 1000);
        cancel("p7a", partial, 400);
        String full = approve("p8", 1000);
        cancel("p8a", full, 400);
        cancel("p8b", full, 600);

        assertAccepted(purchase("ACQ-P7", partial, 1000));
        assertRejected(purchase("ACQ-P8", full, 1000), "ALREADY_CANCELED");
    }

    @Test
    void eachPartialCancelIsRefundedOnce() throws Exception {
        String ext = approve("p9", 1000);
        assertAccepted(purchase("ACQ-P9", ext, 1000));
        String first = cancel("p9a", ext, 400);
        String second = cancel("p9b", ext, 600);

        assertAccepted(refund("R-P1", ext, first, 400));
        assertAccepted(refund("R-P2", ext, second, 600));
        assertRejected(refund("R-P3", ext, first, 400), "ALREADY_REFUNDED");
        assertRejected(refund("R-P4", ext, second, 600), "ALREADY_REFUNDED");
    }

    @Test
    void sameRequestIdReplaysAndDifferentContentIs409() throws Exception {
        String ext = approve("o10", 1000);
        MvcResult first = purchase("ACQ-10", ext, 1000);
        // 처음 접수한 뒤 원승인이 취소돼도 재전송은 처음 응답이다
        cancel("c10", ext, 1000);

        MvcResult second = purchase("ACQ-10", ext, 1000);

        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(second)).isEqualTo(json(first));
        List<String> different = List.of(
                body("ACQ-10", "REFUND", ext, "A-C-x", 1000, "M001", D.toString()),
                body("ACQ-10", "PURCHASE", "A-other", null, 1000, "M001", D.toString()),
                body("ACQ-10", "PURCHASE", ext, null, 999, "M001", D.toString()),
                body("ACQ-10", "PURCHASE", ext, null, 1000, "M002", D.toString()),
                body("ACQ-10", "PURCHASE", ext, null, 1000, "M001", D.plusDays(1).toString()));
        for (String content : different) {
            MvcResult conflict = send(content);
            assertThat(conflict.getResponse().getStatus()).as(content).isEqualTo(409);
            assertThat(json(conflict)).isEqualTo("{\"code\":\"REQUEST_ID_CONFLICT\"}");
        }
        // cancelExtTxId만 다른 경우
        refund("R-10", ext, "A-C-x", 1000);
        assertThat(refund("R-10", ext, "A-C-y", 1000).getResponse().getStatus()).isEqualTo(409);
        assertThat(rowCount()).isEqualTo(2);
        assertThat(column("acquisition_date", "ACQ-10")).isEqualTo("2026-12-18");
    }

    @Test
    void invalidRequestsAre400() throws Exception {
        String ext = approve("o11", 1000);
        String date = D.toString();
        List<String> bodies = List.of(
                body(" ", "PURCHASE", ext, null, 1000, "M001", date),
                body("a".repeat(65), "PURCHASE", ext, null, 1000, "M001", date),
                body("x", "SALE", ext, null, 1000, "M001", date),
                body("x", "purchase", ext, null, 1000, "M001", date),
                body("x", "PURCHASE", ext, null, 0, "M001", date),
                body("x", "PURCHASE", ext, null, -1, "M001", date),
                body("x", "PURCHASE", " ", null, 1000, "M001", date),
                body("x", "PURCHASE", "a".repeat(65), null, 1000, "M001", date),
                body("x", "REFUND", ext, null, 1000, "M001", date),
                body("x", "REFUND", ext, " ", 1000, "M001", date),
                body("x", "REFUND", ext, "a".repeat(65), 1000, "M001", date),
                body("x", "PURCHASE", ext, "A-C-x", 1000, "M001", date),
                body("x", "PURCHASE", ext, null, 1000, " ", date),
                body("x", "PURCHASE", ext, null, 1000, "m".repeat(33), date),
                body("x", "PURCHASE", ext, null, 1000, "M001", "2026-13-01"),
                body("x", "PURCHASE", ext, null, 1000, "M001", "20261218"),
                body("x", "PURCHASE", ext, null, 1000, "M001", "+10000-01-01"),
                body("x", "PURCHASE", ext, null, 1000, "M001", date).replace("1000,", "1000.5,"),
                body("x", "PURCHASE", ext, null, 1000, "M001", date).replace("1000,", "\"1000\","),
                body("x", "PURCHASE", ext, null, 1000, "M001", date).replace("\"x\"", "1"),
                body("x", "PURCHASE", ext, null, 1000, "M001", date).replace("null", "1"),
                "{}", "not json");
        for (String content : bodies) {
            assertThat(send(content).getResponse().getStatus()).as(content).isEqualTo(400);
        }
        assertThat(rowCount()).isZero();
        // 경계값은 통과한다
        assertThat(send(body("a".repeat(64), "PURCHASE", ext, null, 1000, "m".repeat(32), date))
                .getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void concurrentPurchasesWithDifferentRequestIdsAcceptOne() throws Exception {
        String ext = approve("o12", 1000);

        List<MvcResult> results = overlap("ACQ-12a", () -> purchase("ACQ-12a", ext, 1000),
                "ACQ-12b", () -> purchase("ACQ-12b", ext, 1000));

        assertAccepted(results.get(0));
        assertRejected(results.get(1), "ALREADY_ACQUIRED");
    }

    @Test
    void concurrentRefundsWithDifferentRequestIdsAcceptOne() throws Exception {
        String ext = approve("o13", 1000);
        assertAccepted(purchase("ACQ-13", ext, 1000));
        String cancelId = cancel("c13", ext, 1000);

        List<MvcResult> results = overlap("R-13a", () -> refund("R-13a", ext, cancelId, 1000),
                "R-13b", () -> refund("R-13b", ext, cancelId, 1000));

        assertAccepted(results.get(0));
        assertRejected(results.get(1), "ALREADY_REFUNDED");
    }

    /** 첫 요청이 원승인 잠금을 쥔 채 멈춘 사이 두 번째 요청을 잠금 지점까지 보낸다. */
    private List<MvcResult> overlap(String firstId, java.util.concurrent.Callable<MvcResult> firstCall,
            String secondId, java.util.concurrent.Callable<MvcResult> secondCall) throws Exception {
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch secondAttempting = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstLocked.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            return null;
        }).when(hooks).afterOriginalLocked(eq(firstId));
        doAnswer(invocation -> {
            secondAttempting.countDown();
            return null;
        }).when(hooks).beforeOriginalLock(eq(secondId));
        try {
            Future<MvcResult> first = executor.submit(firstCall);
            assertThat(firstLocked.await(5, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> second = executor.submit(secondCall);
            assertThat(secondAttempting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(second.isDone()).isFalse();
            proceed.countDown();
            return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        } finally {
            proceed.countDown();
        }
    }

    @Test
    void acquisitionDateIsRequestedDateWhenOnTime() throws Exception {
        String ext = approve("o14", 1000);
        setClock(REQUESTED_AT.plus(Duration.ofDays(1)));

        assertThat(json(purchase("ACQ-14", ext, 1000))).contains("\"acquisitionDate\":\"2026-12-18\"");
        assertThat(column("requested_business_date", "ACQ-14")).isEqualTo("2026-12-18");
    }

    @Test
    void lateFirstAcceptanceMovesToPreviousMockDay() throws Exception {
        String ext = approve("o15", 1000);
        String other = approve("o16", 1000);
        // D+1의 마지막 순간(KST)까지는 D, D+2 00:00부터는 D+1
        setClock(businessDays.endOf(D.plusDays(1)).minusNanos(1_000));
        assertThat(json(purchase("ACQ-15", ext, 1000))).contains("\"acquisitionDate\":\"2026-12-18\"");
        setClock(businessDays.startOf(D.plusDays(2)));
        assertThat(json(purchase("ACQ-16", other, 1000))).contains("\"acquisitionDate\":\"2026-12-19\"");
        assertThat(column("acquisition_date", "ACQ-16")).isEqualTo("2026-12-19");
    }

    @Test
    void acquisitionDateUsesTimeReadAfterOriginalLock() throws Exception {
        String ext = approve("o20", 1000);
        // 원승인 잠금을 기다리는 사이에 Mock의 날짜가 D+2로 넘어간다
        setClock(businessDays.startOf(D.plusDays(2)).minusNanos(1_000));
        doAnswer(invocation -> {
            clock.fix(businessDays.startOf(D.plusDays(2)));
            return null;
        }).when(hooks).beforeOriginalLock(eq("ACQ-20"));

        assertThat(json(purchase("ACQ-20", ext, 1000))).contains("\"acquisitionDate\":\"2026-12-19\"");
        assertThat(column("accepted_at", "ACQ-20")).isEqualTo("2026-12-19 15:00:00.000000");
    }

    @Test
    void resendOnLaterDayReturnsSameAcquisitionDate() throws Exception {
        String ext = approve("o17", 1000);
        setClock(REQUESTED_AT.plus(Duration.ofDays(1)));
        MvcResult first = purchase("ACQ-17", ext, 1000);
        setClock(REQUESTED_AT.plus(Duration.ofDays(3)));

        MvcResult again = purchase("ACQ-17", ext, 1000);

        assertThat(json(first)).contains("\"acquisitionDate\":\"2026-12-18\"");
        assertThat(json(again)).isEqualTo(json(first));
        assertThat(column("acquisition_date", "ACQ-17")).isEqualTo("2026-12-18");
    }

    @Test
    void businessDayBoundariesFollowSeoulZone() {
        assertThat(businessDays.startOf(D)).isEqualTo(Instant.parse("2026-12-17T15:00:00Z"));
        assertThat(businessDays.endOf(D)).isEqualTo(Instant.parse("2026-12-18T15:00:00Z"));
        assertThat(businessDays.dateOf(Instant.parse("2026-12-18T14:59:59.999999Z"))).isEqualTo(D);
        assertThat(businessDays.dateOf(Instant.parse("2026-12-18T15:00:00Z"))).isEqualTo(D.plusDays(1));
    }

    @Test
    void resetClearsAcquisitionsAndStatsCountThem() throws Exception {
        String ext = approve("o18", 1000);
        purchase("ACQ-18", ext, 1000);
        purchase("ACQ-18", ext, 1000);
        purchase("ACQ-19", ext, 1000);

        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.acquisitionCalls").value(3))
                .andExpect(jsonPath("$.acquisitionAcceptedCount").value(1));

        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());

        assertThat(rowCount()).isZero();
        mockMvc.perform(get("/admin/stats"))
                .andExpect(jsonPath("$.acquisitionCalls").value(0))
                .andExpect(jsonPath("$.acquisitionAcceptedCount").value(0));
    }
}
