package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.transaction.PlatformTransactionManager;

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true",
        "mockpg.admin.fault-injection-enabled=true"})
class PayoutCloseTest extends MockDatabaseTest {

    /** 2026-12-18 09:00 KST */
    private static final Instant AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final LocalDate D = LocalDate.parse("2026-12-18");

    private static final String COLUMNS =
            "payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status\n";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    PlatformTransactionManager txManager;

    @Autowired
    MockClock clock;

    @MockitoSpyBean
    PayoutStore payoutStore;

    @MockitoSpyBean
    StoreHooks hooks;

    private ExecutorService executor;

    @BeforeEach
    void setUp() throws Exception {
        executor = Executors.newSingleThreadExecutor();
        reset();
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        // long 경계 금액이 다른 테스트의 합계에 섞이지 않게 지운다
        reset();
    }

    private void reset() throws Exception {
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        setClock(AT);
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    /** 영업일 date의 09:00 KST로 시계를 옮긴다. */
    private void clockAt(LocalDate date) throws Exception {
        setClock(Instant.parse(date + "T00:00:00Z"));
    }

    private void postOk(String path, String body) throws Exception {
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful());
    }

    private String approve(String requestId, long amount) throws Exception {
        setClock(AT);
        MvcResult result = mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":%d,"authToken":"tok","requestedAt":"%s"}
                        """.formatted(requestId, amount, AT))).andExpect(status().isOk()).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.extTxId");
    }

    private MvcResult claim(String requestId, String kind, String original, String cancelExtTxId, long amount,
            String merchantId, LocalDate businessDate) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/acquisitions").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","kind":"%s","originalExtTxId":"%s","cancelExtTxId":%s,"amount":%d,\
                        "merchantId":"%s","businessDate":"%s"}
                        """.formatted(requestId, kind, original,
                        cancelExtTxId == null ? "null" : "\"" + cancelExtTxId + "\"", amount, merchantId,
                        businessDate))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"ACCEPTED\"");
        return result;
    }

    /** 시계를 AT에 두고 승인한 뒤 매입을 청구한다. 원승인 ID를 돌려준다. */
    private String purchase(String requestId, long amount, String merchantId, LocalDate businessDate)
            throws Exception {
        String ext = approve("auth-" + requestId, amount);
        claim(requestId, "PURCHASE", ext, null, amount, merchantId, businessDate);
        return ext;
    }

    /** D−1에 매입하고 취소한 뒤 D의 환불을 청구한다. */
    private void refund(String requestId, long amount, String merchantId) throws Exception {
        String ext = purchase("P-" + requestId, amount, merchantId, D.minusDays(1));
        postOk("/v1/cancellations", """
                {"cancelRequestId":"c-%s","originalExtTxId":"%s","amount":%d,"requestedAt":"%s"}
                """.formatted(requestId, ext, amount, AT));
        String cancelId = jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = ?", String.class,
                "c-" + requestId);
        claim(requestId, "REFUND", ext, cancelId, amount, merchantId, D);
    }

    private void fault(String requestId, String action, Long value) throws Exception {
        postOk("/admin/acquisition-faults",
                "{\"requestId\":\"%s\",\"action\":\"%s\",\"value\":%s}".formatted(requestId, action, value));
    }

    private MvcResult export(String type, LocalDate date) throws Exception {
        return mockMvc.perform(get("/v1/settlement-files/" + type).param("businessDate", date.toString()))
                .andReturn();
    }

    private String file(String type, LocalDate date) throws Exception {
        MvcResult result = export(type, date);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentType()).isEqualTo("text/csv;charset=UTF-8");
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private String closedThrough() throws Exception {
        String stats = mockMvc.perform(get("/admin/stats")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        return JsonPath.read(stats, "$.closedThrough");
    }

    private LocalDate acquisitionDate(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT acquisition_date FROM mock_acquisition WHERE request_id = ?", LocalDate.class, requestId);
    }

    private String groupOf(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT payout_group_id FROM mock_acquisition WHERE request_id = ?", String.class, requestId);
    }

    private String groupId(String merchantId, LocalDate date) {
        return jdbcTemplate.queryForObject("""
                SELECT payout_group_id FROM mock_payout_group WHERE merchant_id = ? AND acquisition_date = ?
                """, String.class, merchantId, date);
    }

    private static String row(String groupId, String merchantId, String expectedDate, long net, long fee) {
        return "%s,%s,%s,%d,%d,KRW,SCHEDULED\n".formatted(groupId, merchantId, expectedDate, net, fee);
    }

    private static String payoutsFile(LocalDate date, int count, long sum, String... rows) {
        return "HEADER,PAYOUTS,A," + date + ",FINAL\n" + COLUMNS
                + String.join("", List.of(rows).stream().sorted().toList())
                + "TRAILER," + count + "," + sum + "\n";
    }

    private void assertNotClosedBy500(LocalDate date) throws Exception {
        assertThat(export("payouts", date).getResponse().getStatus()).isEqualTo(500);
        assertThat(closedThrough()).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mock_payout_group WHERE closed_at IS NOT NULL", Long.class)).isZero();
    }

    @Test
    void exportingPayoutsClosesThatDayAndEarlier() throws Exception {
        purchase("ACQ-old", 1_000, "M001", D.minusDays(1));
        clockAt(D.plusDays(1));
        assertThat(closedThrough()).isNull();

        file("payouts", D);
        assertThat(closedThrough()).isEqualTo("2026-12-18");
        // D 이전 영업일의 그룹도 함께 닫힌다
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mock_payout_group WHERE closed_at IS NULL", Long.class)).isZero();

        file("payouts", D.minusDays(2));
        assertThat(closedThrough()).isEqualTo("2026-12-18");
    }

    @Test
    void acquisitionDateIsLatestOfThreeTerms() throws Exception {
        // 4a와 같은 경우: 닫힘 없음, 시계 D+1, 요청 D
        String ext = approve("a0", 100);
        clockAt(D.plusDays(1));
        claim("ACQ-0", "PURCHASE", ext, null, 100, "M001", D);
        assertThat(acquisitionDate("ACQ-0")).isEqualTo(D);

        // (가) 요청 영업일이 가장 늦다
        ext = approve("a1", 100);
        clockAt(D.plusDays(1));
        claim("ACQ-1", "PURCHASE", ext, null, 100, "M001", D.plusDays(2));
        assertThat(acquisitionDate("ACQ-1")).isEqualTo(D.plusDays(2));

        // (나) 접수한 날 − 1일이 가장 늦다
        ext = approve("a2", 100);
        clockAt(D.plusDays(3));
        claim("ACQ-2", "PURCHASE", ext, null, 100, "M001", D);
        assertThat(acquisitionDate("ACQ-2")).isEqualTo(D.plusDays(2));

        // (다) 닫힌 영업일 + 1일이 가장 늦다
        ext = approve("a3", 100);
        clockAt(D.plusDays(1));
        file("payouts", D);
        claim("ACQ-3", "PURCHASE", ext, null, 100, "M001", D);
        assertThat(acquisitionDate("ACQ-3")).isEqualTo(D.plusDays(1));
    }

    @Test
    void delayFaultAddsDaysOnTopAndGroupFollows() throws Exception {
        clockAt(D.plusDays(1));
        file("payouts", D);
        String ext = approve("d1", 1_000);
        clockAt(D.plusDays(1));
        fault("ACQ-d", "DELAY", 1L);

        claim("ACQ-d", "PURCHASE", ext, null, 1_000, "M001", D);

        assertThat(acquisitionDate("ACQ-d")).isEqualTo(D.plusDays(2));
        assertThat(groupOf("ACQ-d")).isEqualTo(groupId("M001", D.plusDays(2))).startsWith("A-PG-");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_payout_group", Long.class)).isEqualTo(1);
    }

    @Test
    void closedFilesAreByteStable() throws Exception {
        purchase("ACQ-1", 1_000, "M001", D);
        String later = approve("later", 2_000);
        clockAt(D.plusDays(1));
        String payouts = file("payouts", D);
        String acquisitions = file("acquisitions", D);

        claim("ACQ-2", "PURCHASE", later, null, 2_000, "M001", D);

        assertThat(acquisitionDate("ACQ-2")).isEqualTo(D.plusDays(1));
        assertThat(file("payouts", D)).isEqualTo(payouts);
        assertThat(file("acquisitions", D)).isEqualTo(acquisitions);
    }

    @Test
    void closedGroupSurvivesPolicyChange() throws Exception {
        purchase("ACQ-1", 100_000, "M001", D);
        clockAt(D.plusDays(1));
        payoutStore.close(D);
        List<PayoutStore.PayoutGroup> before = payoutStore.closedGroups(D);

        PayoutStore changed = new PayoutStore(jdbcTemplate, txManager, clock,
                new PayoutPolicy(5, new BigDecimal("0.02")), "A");
        changed.close(D);
        // 다음 영업일까지 닫아도 이미 닫힌 그룹은 다시 계산하지 않는다
        clockAt(D.plusDays(2));
        changed.close(D.plusDays(1));

        assertThat(changed.closedThrough()).isEqualTo(D.plusDays(1));
        assertThat(before).containsExactly(new PayoutStore.PayoutGroup(groupId("M001", D), "M001",
                D.plusDays(2), 98_500, 1_500));
        assertThat(changed.closedGroups(D)).isEqualTo(before);
    }

    @Test
    void closeWaitsForInFlightAcceptance() throws Exception {
        String ext = approve("w1", 1_000);
        clockAt(D.plusDays(1));
        AtomicReference<Future<String>> closing = new AtomicReference<>();
        CountDownLatch closeStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            closeStarted.countDown();
            return invocation.callRealMethod();
        }).when(payoutStore).close(D);
        doAnswer(invocation -> {
            closing.set(executor.submit(() -> file("payouts", D)));
            // 닫기가 시작한 것을 먼저 확인한다. 아니면 스레드 배정이 늦은 것도 시간 초과가 된다
            assertThat(closeStarted.await(5, TimeUnit.SECONDS)).isTrue();
            // 접수가 닫힘 행을 잡고 있는 동안 닫기는 끝나지 못한다
            assertThatThrownBy(() -> closing.get().get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            return null;
        }).when(hooks).afterClosedThroughRead(anyString());

        claim("ACQ-w", "PURCHASE", ext, null, 1_000, "M001", D);

        String payouts = closing.get().get(5, TimeUnit.SECONDS);
        assertThat(acquisitionDate("ACQ-w")).isEqualTo(D);
        assertThat(payouts).isEqualTo(payoutsFile(D, 1, 985,
                row(groupId("M001", D), "M001", "2026-12-20", 985, 15)));
    }

    @Test
    void acquisitionsReadCloseStateBeforeRows() throws Exception {
        String first = approve("p1", 1_000);
        String second = approve("p2", 2_000);
        clockAt(D.plusDays(1));
        claim("ACQ-1", "PURCHASE", first, null, 1_000, "M001", D);
        // 닫힘을 읽은 직후, 행을 읽기 전에 새 접수와 닫기가 끼어든다
        doAnswer(invocation -> {
            Object closedBefore = invocation.callRealMethod();
            executor.submit(() -> {
                claim("ACQ-2", "PURCHASE", second, null, 2_000, "M001", D);
                payoutStore.close(D);
                return null;
            }).get(5, TimeUnit.SECONDS);
            return closedBefore;
        }).when(payoutStore).closedThrough();

        String acquisitions = file("acquisitions", D);

        // 닫힘을 먼저 읽었으므로 PARTIAL이고, 뒤에 읽은 행에는 끼어든 접수까지 들어 있다.
        // 순서가 반대면 ACQ-2가 빠진다(닫힘이 앞서 끝났다면 그 행 집합에 FINAL이 붙는다)
        assertThat(acquisitions).startsWith("HEADER,ACQUISITIONS,A,2026-12-18,PARTIAL\n")
                .contains("ACQ-1", "ACQ-2");
    }

    @Test
    void unfinishedDayIs409AndDoesNotClose() throws Exception {
        String ext = approve("u1", 100);
        setClock(Instant.parse("2026-12-18T14:59:59.999999Z"));
        for (LocalDate date : new LocalDate[] {D, D.plusDays(1)}) {
            MvcResult result = export("payouts", date);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(result.getResponse().getContentAsString())
                    .isEqualTo("{\"code\":\"BUSINESS_DATE_NOT_ENDED\"}");
        }
        mockMvc.perform(get("/v1/settlement-files/payouts").param("businessDate", "20261218"))
                .andExpect(status().isBadRequest());
        assertThat(closedThrough()).isNull();

        claim("ACQ-u", "PURCHASE", ext, null, 100, "M001", D);
        assertThat(acquisitionDate("ACQ-u")).isEqualTo(D);
    }

    @Test
    void headIs405AndDoesNotClose() throws Exception {
        String ext = approve("h1", 100);
        clockAt(D.plusDays(1));
        for (String type : new String[] {"transactions", "acquisitions", "payouts"}) {
            mockMvc.perform(head("/v1/settlement-files/" + type).param("businessDate", D.toString()))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(header().string("Cache-Control", "no-store"));
        }
        assertThat(closedThrough()).isNull();

        claim("ACQ-h", "PURCHASE", ext, null, 100, "M001", D);
        assertThat(acquisitionDate("ACQ-h")).isEqualTo(D);
    }

    @Test
    void responsesAreNoStore() throws Exception {
        clockAt(D.plusDays(1));
        for (String type : new String[] {"transactions", "acquisitions", "payouts"}) {
            for (LocalDate date : new LocalDate[] {D, D.plusDays(5)}) {
                assertThat(export(type, date).getResponse().getHeader("Cache-Control")).as(type)
                        .isEqualTo("no-store");
            }
        }
    }

    @Test
    void groupMath() throws Exception {
        refund("R-1", 30_000, "M001");
        purchase("ACQ-1", 100_000, "M001", D);
        purchase("ACQ-2", 110_000, "M001", D);
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 1, 177_300,
                row(groupId("M001", D), "M001", "2026-12-20", 177_300, 2_700)));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT gross_amount FROM mock_payout_group WHERE payout_group_id = ?", Long.class,
                groupId("M001", D))).isEqualTo(180_000);
    }

    @Test
    void dropAndRejectAreNotInGroup() throws Exception {
        fault("ACQ-drop", "DROP", null);
        fault("ACQ-reject", "REJECT", null);
        purchase("ACQ-drop", 1_000, "M001", D);
        purchase("ACQ-reject", 2_000, "M001", D);
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 0, 0));
        assertThat(groupOf("ACQ-drop")).isNull();
        assertThat(groupOf("ACQ-reject")).isNull();
    }

    @Test
    void refundOnlyGroupIsNegativeWithZeroFee() throws Exception {
        refund("R-1", 30_000, "M001");
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 1, -30_000,
                row(groupId("M001", D), "M001", "2026-12-20", -30_000, 0)));
    }

    @Test
    void feeIsFlooredOnceOnGroupSum() throws Exception {
        for (int i = 0; i < 3; i++) {
            purchase("ACQ-" + i, 11_111, "M001", D);
        }
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 1, 32_834,
                row(groupId("M001", D), "M001", "2026-12-20", 32_834, 499)));
    }

    @Test
    void merchantsDifferingOnlyInCaseAreSeparateGroups() throws Exception {
        purchase("ACQ-1", 1_000, "M001", D);
        purchase("ACQ-2", 2_000, "m001", D);
        clockAt(D.plusDays(1));

        assertThat(groupOf("ACQ-1")).isNotEqualTo(groupOf("ACQ-2"));
        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 2, 2_955,
                row(groupOf("ACQ-1"), "M001", "2026-12-20", 985, 15),
                row(groupOf("ACQ-2"), "m001", "2026-12-20", 1_970, 30)));
    }

    @Test
    void emptyDayHasHeaderAndTrailerOnly() throws Exception {
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D))
                .isEqualTo("HEADER,PAYOUTS,A,2026-12-18,FINAL\n" + COLUMNS + "TRAILER,0,0\n");
    }

    @Test
    void negativeNetAmountSumInTrailer() throws Exception {
        refund("R-1", 30_000, "M001");
        refund("R-2", 500, "M002");
        clockAt(D.plusDays(1));

        assertThat(file("payouts", D)).endsWith("TRAILER,2,-30500\n");
    }

    @Test
    void groupSumOverflowIs500AndDoesNotClose() throws Exception {
        purchase("ACQ-1", Long.MAX_VALUE, "M001", D);
        purchase("ACQ-2", 1, "M001", D);
        clockAt(D.plusDays(1));

        assertNotClosedBy500(D);
    }

    @Test
    void fileSumOverflowAcrossGroupsIs500AndDoesNotClose() throws Exception {
        purchase("ACQ-1", Long.MAX_VALUE, "M001", D);
        purchase("ACQ-2", Long.MAX_VALUE, "M002", D);
        clockAt(D.plusDays(1));

        assertNotClosedBy500(D);
        // 뒤 영업일을 닫아도 그날의 합계가 넘치면 닫지 않는다
        clockAt(D.plusDays(2));
        assertNotClosedBy500(D.plusDays(1));
    }

    @Test
    void mixedSignTotalsThatFitAreExported() throws Exception {
        // 한 그룹: PURCHASE 둘만 더하면 넘치지만 REFUND까지 더하면 범위 안이다
        refund("R-1", 1_000, "M001");
        purchase("ACQ-1", Long.MAX_VALUE - 10, "M001", D);
        purchase("ACQ-2", 100, "M001", D);
        clockAt(D.plusDays(1));
        long gross = Long.MAX_VALUE - 910;
        long fee = new PayoutPolicy(2, new BigDecimal("0.015")).feeOf(gross);

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 1, gross - fee,
                row(groupId("M001", D), "M001", "2026-12-20", gross - fee, fee)));
        assertThat(closedThrough()).isEqualTo("2026-12-18");

        // 한 영업일의 세 그룹: 앞의 두 순액만 더하면 넘치지만 전체 합은 범위 안이다
        reset();
        long huge = Long.MAX_VALUE / 10 * 6;
        purchase("ACQ-1", huge, "M001", D);
        purchase("ACQ-2", huge, "M002", D);
        refund("R-3", huge, "M003");
        // 파일의 행 순서(payoutGroupId 순)를 고정한다
        int order = 1;
        for (String merchantId : new String[] {"M001", "M002", "M003"}) {
            String from = groupId(merchantId, D);
            String to = "A-PG-" + order++;
            jdbcTemplate.update("UPDATE mock_payout_group SET payout_group_id = ? WHERE payout_group_id = ?",
                    to, from);
            jdbcTemplate.update("UPDATE mock_acquisition SET payout_group_id = ? WHERE payout_group_id = ?",
                    to, from);
        }
        clockAt(D.plusDays(1));
        long hugeFee = new PayoutPolicy(2, new BigDecimal("0.015")).feeOf(huge);
        long net = huge - hugeFee;

        assertThat(file("payouts", D)).isEqualTo(payoutsFile(D, 3, net - huge + net,
                row("A-PG-1", "M001", "2026-12-20", net, hugeFee),
                row("A-PG-2", "M002", "2026-12-20", net, hugeFee),
                row("A-PG-3", "M003", "2026-12-20", -huge, 0)));
        assertThat(closedThrough()).isEqualTo("2026-12-18");
    }

    @Test
    void resetClearsClosedDayAndGroups() throws Exception {
        purchase("ACQ-1", 1_000, "M001", D);
        clockAt(D.plusDays(1));
        file("payouts", D);

        reset();

        assertThat(closedThrough()).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mock_payout_group", Long.class)).isZero();
        purchase("ACQ-2", 1_000, "M001", D);
        assertThat(acquisitionDate("ACQ-2")).isEqualTo(D);
    }

    @Test
    void resendAfterCloseReturnsFirstAcquisitionDate() throws Exception {
        String ext = approve("s1", 1_000);
        MvcResult first = claim("ACQ-s", "PURCHASE", ext, null, 1_000, "M001", D);
        clockAt(D.plusDays(1));
        file("payouts", D);

        MvcResult again = claim("ACQ-s", "PURCHASE", ext, null, 1_000, "M001", D);

        assertThat(again.getResponse().getContentAsString())
                .isEqualTo(first.getResponse().getContentAsString())
                .contains("\"acquisitionDate\":\"2026-12-18\"");
    }
}
