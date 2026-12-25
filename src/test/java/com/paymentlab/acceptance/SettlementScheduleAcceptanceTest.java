package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.SettlementAsyncExecutor;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.batch.DailyChainWorker;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.AsyncRuns;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.PrematurePayoutWatch;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.SourceFileFixtures;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestGatewayFaults;
import com.paymentlab.support.TestRoutePolicies;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 일별 체인 스케줄과 비동기 실행의 인수 테스트(Phase 4d 설계 6장). 운영 명령과 조회는 운영 API로, 주기는
 * {@link DailyChainWorker#runOnce}로 직접 부른다. 스케줄은 꺼 둔 채 시작 영업일만 준다. 청크 크기는 결과를
 * 바꾸지 않고, 연속 무응답 상한은 결제사 B의 청구가 한 건인 시나리오에서 멈추도록 1로 둔다.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"settlement.schedule.start-date=2026-12-16",
        "settlement.submit.halt-after-unresponsive=1", "settlement.close.chunk-size=1"})
class SettlementScheduleAcceptanceTest extends RecoveryScenarios {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-acceptance";
    private static final String REASON = "인수 테스트";
    private static final String SCHEDULER = "system:scheduler";
    private static final long MEMBER_ID = 1L;
    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final LocalDate THIRD_DAY = DAY.plusDays(2);
    private static final List<String> PROVIDERS = List.of("A", "B");
    /** 지급 예정 파일의 순액 컬럼. */
    private static final int PAYOUT_NET_COLUMN = 3;

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    CancelService cancelService;
    @Autowired
    DailyChainWorker worker;
    @Autowired
    SettlementProperties properties;
    @Autowired
    BusinessCalendar calendar;
    @Autowired
    SettlementAsyncExecutor asyncExecutor;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SourceFileParser parser;

    private PrematurePayoutWatch watch;
    /** 마지막 결제 뒤의 결제·포인트 행. 정산은 이를 바꾸지 않는다. */
    private LedgerSnapshot ledger;

    @BeforeEach
    void watchPayoutDownloads() {
        watch = new PrematurePayoutWatch(jdbcTemplate, calendar, testTime.clock(), DAY,
                properties.schedule().submitWait());
        doAnswer(invocation -> {
            watch.observe(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(hooks).beforeChainStep(any(), any(), any());
        ledger = null;
    }

    @AfterEach
    void commonChecks() throws InterruptedException {
        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());
        routePolicies.restoreSeed();
        watch.assertNoViolation();
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
        assertThat(ledger).as("마지막 결제 뒤의 스냅샷(takeLedger)").isNotNull();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(ledger);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    // ---- 결제 ----

    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, amount, "mock-approve"))
                .view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    private void payOnB(String orderRef, long amount) {
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        pay(orderRef, amount);
        routePolicies.restoreSeed();
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    private void takeLedger() {
        ledger = LedgerSnapshot.take(jdbcTemplate);
    }

    /** S-3의 결제(A는 PDF 예시, B는 80,000원 한 건)만 하고 D+1의 영업 시간대로 옮긴다. */
    private void paidDay() {
        pay("O-1", 100_000);
        pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + canceled, canceled));
        payOnB("O-B", 80_000);
        nextDay();
        takeLedger();
    }

    // ---- 주기 ----

    private DailyChainWorker.TickResult tick() {
        return worker.runOnce("test");
    }

    /** 그 영업일 행의 다음 시도 시각으로 시계를 옮기고 주기를 돌린다. */
    private DailyChainWorker.TickResult tickAfterBackoff(LocalDate businessDate) throws Exception {
        testTime.set(Instant.parse(scheduleDay(businessDate).get("day").get("nextAttemptAt").asString()));
        return tick();
    }

    // ---- 운영 API ----

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions postOps(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(authed(post(BASE + path)).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body)));
    }

    private JsonNode query(String path) throws Exception {
        return json(mockMvc.perform(authed(get(BASE + path))).andExpect(status().isOk()));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<JsonNode> items(JsonNode page) {
        return page.get("items").valueStream().toList();
    }

    private JsonNode scheduleDay(LocalDate businessDate) throws Exception {
        return query("/schedule/days/" + businessDate);
    }

    private String dayStatus(LocalDate businessDate) throws Exception {
        return scheduleDay(businessDate).get("day").get("status").asString();
    }

    /** 결제사의 단계 판정. "단계=상태" 또는 "단계=상태(까닭)" 형식이다. */
    private List<String> steps(LocalDate businessDate, String provider) throws Exception {
        return scheduleDay(businessDate).get("providers").valueStream()
                .filter(node -> node.get("provider").asString().equals(provider))
                .flatMap(node -> node.get("steps").valueStream())
                .map(step -> step.get("step").asString() + "=" + step.get("state").asString()
                        + (step.get("cause").isNull() ? "" : "(" + step.get("cause").asString() + ")"))
                .toList();
    }

    /** 스케줄이 실행한 작업. 실행 순(ID 순)이다. jobType이 null이면 전부다. */
    private List<JsonNode> schedulerRuns(String jobType) throws Exception {
        String filter = jobType == null ? "" : "&jobType=" + jobType;
        JsonNode page = query("/job-runs?triggeredBy=" + SCHEDULER + "&size=100" + filter);
        assertThat(page.get("totalElements").asLong()).isLessThanOrEqualTo(100);
        return items(page).reversed();
    }

    /** "종류 scope 영업일" 형식. */
    private List<String> scheduled() throws Exception {
        return schedulerRuns(null).stream()
                .map(run -> run.get("jobType").asString() + " " + run.get("scope").asString() + " "
                        + run.get("businessDate").asString())
                .toList();
    }

    private static List<String> runsOf(LocalDate date, String... jobs) {
        return List.of(jobs).stream().map(job -> job + " " + date).toList();
    }

    private List<JsonNode> closes(LocalDate businessDate) throws Exception {
        return items(query("/closes?businessDate=" + businessDate));
    }

    private JsonNode closeOfRevision(LocalDate businessDate, int revision) throws Exception {
        return closes(businessDate).stream()
                .filter(run -> run.get("revision").asInt() == revision)
                .findFirst().orElseThrow();
    }

    private List<String> itemProviders(LocalDate businessDate, int revision) throws Exception {
        long id = closeOfRevision(businessDate, revision).get("id").asLong();
        return items(query("/closes/" + id + "/items")).stream()
                .map(item -> item.get("provider").asString())
                .sorted()
                .toList();
    }

    private List<JsonNode> openIssues() throws Exception {
        return items(query("/issues?status=OPEN&size=100"));
    }

    private void closeIssue(long issueId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reason", REASON);
        body.put("adjustmentRef", null);
        postOps("/issues/" + issueId + "/close", body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    private ResultActions revalidate(long fileId) throws Exception {
        return postOps("/source-files/" + fileId + "/revalidate", Map.of("reason", REASON));
    }

    // ---- 기대 해시 ----

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record"
                + " WHERE provider = ? AND business_date = ?", String.class, provider, DAY);
    }

    private void addLines(ExpectedSnapshot expected, String provider) {
        jdbcTemplate.query("SELECT external_acquisition_id, request_id, amount FROM acquisition_record"
                + " WHERE provider = ? AND business_date = ? AND status = 'ACQUIRED'", rs -> {
                    expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"), "PURCHASE",
                            rs.getLong("amount"), rs.getLong("amount"), true, null);
                }, provider, DAY);
    }

    /** S-3의 1회차 해시. 금액은 시나리오의 값이고 외부 ID만 적재한 행에서 읽는다. */
    private String expectedS3Hash() {
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1")
                .group("A", groupId("A"), DAY.plusDays(2), "SCHEDULED", 210_000, 0, 210_000, "0.015", 3_150,
                        206_850, 3_150, 210_000, 206_850, 0);
        addLines(expected, "A");
        expected.group("B", groupId("B"), DAY.plusDays(2), "SCHEDULED", 80_000, 0, 80_000, "0.015", 1_200, 78_800,
                1_200, 80_000, 78_800, 0);
        addLines(expected, "B");
        return expected.hash();
    }

    // ---- 시나리오 ----

    @Test
    void ch1_scheduleRunsTheDayAndClosesWithExpectedHash() throws Exception {
        paidDay();

        tick();

        assertThat(closes(DAY))
                .extracting(run -> run.get("revision").asInt(), run -> run.get("status").asString(),
                        run -> run.get("snapshotHash").asString())
                .containsExactly(tuple(1, "CLOSED", expectedS3Hash()));
        assertThat(dayStatus(DAY)).isEqualTo("DONE");
        List<String> expected = new ArrayList<>();
        for (String provider : PROVIDERS) {
            expected.addAll(runsOf(DAY, "SUBMIT_ACQUISITION " + provider, "IMPORT_TRANSACTIONS " + provider,
                    "IMPORT_PAYOUTS " + provider, "IMPORT_ACQUISITIONS " + provider));
        }
        expected.addAll(runsOf(DAY, "RECONCILE *", "CLOSE_SETTLEMENT *"));
        assertThat(expected).hasSize(10);
        assertThat(scheduled()).containsExactlyElementsOf(expected);
        assertThat(schedulerRuns(null)).allSatisfy(run -> {
            assertThat(run.get("status").asString()).isEqualTo("SUCCEEDED");
            assertThat(run.get("triggeredBy").asString()).isEqualTo(SCHEDULER);
        });
    }

    @Test
    void ch4ch5_unresponsiveProviderIsIsolatedThenCaughtUp() throws Exception {
        paidDay();
        TestGatewayFaults.neverReaches(settlementGateway, submission -> submission.provider().equals("B"));

        tick();

        assertThat(schedulerRuns("SUBMIT_ACQUISITION"))
                .extracting(run -> run.get("scope").asString(), run -> run.get("status").asString(),
                        run -> run.get("failureCode").isNull() ? null : run.get("failureCode").asString())
                .containsExactly(tuple("A", "SUCCEEDED", null),
                        tuple("B", "FAILED", "SETTLEMENT_PROVIDER_UNRESPONSIVE"));
        assertThat(closes(DAY)).hasSize(1);
        assertThat(itemProviders(DAY, 1)).containsExactly("A");
        assertThat(dayStatus(DAY)).isEqualTo("OPEN");
        assertThat(steps(DAY, "A")).containsExactly("SUBMIT=DONE", "TRANSACTIONS=DONE", "PAYOUTS=DONE",
                "ACQUISITIONS=DONE");
        assertThat(steps(DAY, "B")).containsExactly("SUBMIT=RUN", "TRANSACTIONS=DONE",
                "PAYOUTS=WAITING(SUBMIT_PENDING)", "ACQUISITIONS=WAITING(PAYOUTS_PENDING)");
        assertThat(scheduleDay(DAY).get("day").get("lastDetail").asString()).contains("B:SUBMIT=RUN");
        String firstHash = closeOfRevision(DAY, 1).get("snapshotHash").asString();
        int before = scheduled().size();

        TestGatewayFaults.heal(settlementGateway);
        tickAfterBackoff(DAY);

        assertThat(scheduled().subList(before, scheduled().size())).containsExactlyElementsOf(runsOf(DAY,
                "SUBMIT_ACQUISITION B", "IMPORT_PAYOUTS B", "IMPORT_ACQUISITIONS B", "RECONCILE *",
                "CLOSE_SETTLEMENT *"));
        assertThat(closeOfRevision(DAY, 2).get("status").asString()).isEqualTo("CLOSED");
        assertThat(itemProviders(DAY, 2)).containsExactly("B");
        assertThat(closeOfRevision(DAY, 1).get("snapshotHash").asString()).isEqualTo(firstHash);
        assertThat(dayStatus(DAY)).isEqualTo("DONE");
    }

    @Test
    void ch9prime_backlogSurfacesLateAcquisitionAndNeedsManualClose() throws Exception {
        pay("O-1", 100_000);
        nextDay();
        pay("O-2", 110_000);
        nextDay();
        pay("O-3", 120_000);
        nextDay();
        takeLedger();

        tick();

        // D와 D+1의 ①은 기한이 지나 실행하지 않고, D+2의 ①이 세 날의 원장을 청구한다
        assertThat(schedulerRuns("SUBMIT_ACQUISITION"))
                .extracting(run -> run.get("businessDate").asString(), run -> run.get("scope").asString())
                .containsExactly(tuple(THIRD_DAY.toString(), "A"), tuple(THIRD_DAY.toString(), "B"));
        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM acquisition_request", LocalDate.class))
                .containsExactly(THIRD_DAY, THIRD_DAY, THIRD_DAY);
        for (LocalDate date : List.of(DAY, NEXT_DAY)) {
            assertThat(dayStatus(date)).as("%s", date).isEqualTo("DONE");
            assertThat(closes(date)).as("%s", date).isEmpty();
        }
        assertThat(openIssues())
                .extracting(issue -> issue.get("issueType").asString())
                .containsExactly("ACQUISITION_LATE", "ACQUISITION_LATE");
        assertThat(closes(THIRD_DAY)).isEmpty();
        assertThat(dayStatus(THIRD_DAY)).isEqualTo("OPEN");
        assertThat(scheduleDay(THIRD_DAY).get("excluded").asInt()).isEqualTo(1);
        assertThat(query("/closes/candidates?businessDate=" + THIRD_DAY).get("candidates").valueStream().toList())
                .extracting(candidate -> candidate.get("provider").asString(),
                        candidate -> candidate.get("exclusionReason").asString())
                .containsExactly(tuple("A", "OPEN_ISSUE"));

        for (JsonNode issue : openIssues()) {
            closeIssue(issue.get("id").asLong());
        }
        tickAfterBackoff(THIRD_DAY);

        assertThat(closes(THIRD_DAY))
                .extracting(run -> run.get("revision").asInt(), run -> run.get("status").asString())
                .containsExactly(tuple(1, "CLOSED"));
        assertThat(itemProviders(THIRD_DAY, 1)).containsExactly("A");
        assertThat(dayStatus(THIRD_DAY)).isEqualTo("DONE");
    }

    /** B의 지급 예정 내려받기를 순액이 100원 많은 파일로 바꾼다. */
    private void inflatePayoutOfB() {
        doAnswer(invocation -> {
            SettlementFileResult.Downloaded downloaded = (SettlementFileResult.Downloaded) invocation.callRealMethod();
            return new SettlementFileResult.Downloaded(CsvTamper.of(downloaded.content())
                    .replace(row -> true, row -> {
                        List<String> copy = new ArrayList<>(row);
                        copy.set(PAYOUT_NET_COLUMN, Long.toString(Long.parseLong(copy.get(PAYOUT_NET_COLUMN)) + 100));
                        return copy;
                    })
                    .build());
        }).when(settlementGateway).download(eq("B"), eq("payouts"), eq(DAY), anyLong());
    }

    @Test
    void ch15_manualCloseLeadsToNextRevisionWithoutAnyJobCall() throws Exception {
        paidDay();
        inflatePayoutOfB();

        tick();

        assertThat(itemProviders(DAY, 1)).containsExactly("A");
        assertThat(dayStatus(DAY)).isEqualTo("OPEN");
        assertThat(openIssues())
                .extracting(issue -> issue.get("issueType").asString(), issue -> issue.get("provider").asString())
                .containsExactly(tuple("PAYOUT_GROSS_MISMATCH", "B"));
        List<String> firstRuns = scheduled();

        // 이슈가 열려 있는 동안의 주기는 영업일을 다시 보기만 한다
        for (int i = 0; i < 3; i++) {
            assertThat(tickAfterBackoff(DAY).daysAttempted()).isEqualTo(1);
        }
        assertThat(scheduled()).isEqualTo(firstRuns);
        assertThat(closes(DAY)).hasSize(1);

        closeIssue(openIssues().getFirst().get("id").asLong());
        tickAfterBackoff(DAY);

        assertThat(scheduled().subList(firstRuns.size(), scheduled().size()))
                .containsExactlyElementsOf(runsOf(DAY, "CLOSE_SETTLEMENT *"));
        assertThat(closeOfRevision(DAY, 2).get("status").asString()).isEqualTo("CLOSED");
        assertThat(itemProviders(DAY, 2)).containsExactly("B");
        assertThat(dayStatus(DAY)).isEqualTo("DONE");
        // 사람이 실행한 작업은 없고 운영 명령은 이슈 종결 하나다
        assertThat(query("/job-runs?size=100").get("totalElements").asLong()).isEqualTo(scheduled().size());
        assertThat(jdbcTemplate.queryForList("SELECT action FROM ops_audit_log", String.class))
                .containsExactly("CLOSE_ISSUE");
    }

    @Test
    void ch18rv8_rejectedPayoutIsUnblockedByRevalidation() throws Exception {
        paidDay();
        SourceFileFixtures.rejectWhen(parser, SourceType.PAYOUTS, "B", DAY, RejectReason.MERCHANT_MISMATCH);

        tick();

        // 내려받기는 실제로 일어나 결제사의 D가 닫힌 뒤에 거부됐다
        assertThat(mockGatewayB.stats().closedThrough()).isEqualTo(DAY);
        for (int i = 0; i < 3; i++) {
            assertThat(tickAfterBackoff(DAY).daysAttempted()).isEqualTo(1);
        }
        assertThat(schedulerRuns("IMPORT_PAYOUTS").stream()
                .filter(run -> run.get("scope").asString().equals("B")).toList())
                .extracting(run -> run.get("status").asString(), run -> run.get("failureCode").asString())
                .containsExactly(tuple("FAILED", "SOURCE_FILE_REJECTED"));
        assertThat(schedulerRuns("IMPORT_ACQUISITIONS"))
                .extracting(run -> run.get("scope").asString())
                .containsExactly("A");
        assertThat(steps(DAY, "B")).containsExactly("SUBMIT=DONE", "TRANSACTIONS=DONE",
                "PAYOUTS=BLOCKED(REJECTED_FILE)", "ACQUISITIONS=WAITING(PAYOUTS_PENDING)");
        assertThat(itemProviders(DAY, 1)).containsExactly("A");
        assertThat(dayStatus(DAY)).isEqualTo("OPEN");

        JsonNode files = query("/source-files?type=PAYOUTS&source=B&businessDate=" + DAY + "&status=REJECTED");
        assertThat(items(files))
                .extracting(file -> file.get("rejectReason").asString())
                .containsExactly("MERCHANT_MISMATCH");
        long fileId = items(files).getFirst().get("id").asLong();
        assertThat(schedulerRuns("IMPORT_PAYOUTS").getLast().get("failureDetail").asString())
                .isEqualTo("date=" + DAY + " reason=MERCHANT_MISMATCH file=" + fileId);
        int before = scheduled().size();

        SourceFileFixtures.acceptAgain(parser);
        revalidate(fileId).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        tickAfterBackoff(DAY);

        assertThat(scheduled().subList(before, scheduled().size())).containsExactlyElementsOf(runsOf(DAY,
                "IMPORT_ACQUISITIONS B", "RECONCILE *", "CLOSE_SETTLEMENT *"));
        assertThat(items(query("/source-files?type=ACQUISITIONS&source=B&businessDate=" + DAY + "&status=LOADED")))
                .extracting(file -> file.get("completeness").asString())
                .containsExactly("FINAL");
        assertThat(closeOfRevision(DAY, 2).get("status").asString()).isEqualTo("CLOSED");
        assertThat(itemProviders(DAY, 2)).containsExactly("B");
        assertThat(dayStatus(DAY)).isEqualTo("DONE");
    }

    /** async 작업을 요청해 202를 받는다. 앞 실행이 여유를 놓기 전의 503은 상한 안에서 다시 보낸다. */
    private long postAsync(JobType type, String provider) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobType", type.name());
        body.put("businessDate", DAY.toString());
        if (provider != null) {
            body.put("provider", provider);
        }
        body.put("reason", REASON);
        body.put("async", true);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            ResultActions result = postOps("/jobs", body);
            if (result.andReturn().getResponse().getStatus() != 503 || System.nanoTime() > deadline) {
                long runId = json(result.andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.status").value("RUNNING"))).get("runId").asLong();
                assertThat(result.andReturn().getResponse().getHeader("Location"))
                        .isEqualTo(BASE + "/job-runs/" + runId);
                return runId;
            }
            result.andExpect(jsonPath("$.code").value("SETTLEMENT_ASYNC_BUSY"));
            Thread.sleep(20);
        }
    }

    /** 실행 기록이 SUCCEEDED가 될 때까지 조회한다(상한 5초). */
    private void runAsync(JobType type, String provider) throws Exception {
        long runId = postAsync(type, provider);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        JsonNode run = query("/job-runs/" + runId);
        while (run.get("status").asString().equals("RUNNING") && System.nanoTime() < deadline) {
            Thread.sleep(20);
            run = query("/job-runs/" + runId);
        }
        assertThat(run.get("status").asString()).as("%s %s", type, provider).isEqualTo("SUCCEEDED");
    }

    @Test
    void as1_asyncJobThroughApiWhileScheduleIsOff() throws Exception {
        paidDay();

        for (String provider : PROVIDERS) {
            runAsync(JobType.SUBMIT_ACQUISITION, provider);
        }
        for (String provider : PROVIDERS) {
            runAsync(JobType.IMPORT_TRANSACTIONS, provider);
            runAsync(JobType.IMPORT_PAYOUTS, provider);
            runAsync(JobType.IMPORT_ACQUISITIONS, provider);
        }
        runAsync(JobType.RECONCILE, null);
        runAsync(JobType.CLOSE_SETTLEMENT, null);

        assertThat(closes(DAY))
                .extracting(run -> run.get("revision").asInt(), run -> run.get("status").asString(),
                        run -> run.get("snapshotHash").asString())
                .containsExactly(tuple(1, "CLOSED", expectedS3Hash()));
        assertThat(query("/job-runs?size=100").get("totalElements").asLong()).isEqualTo(10);
        assertThat(schedulerRuns(null)).isEmpty();
        assertThat(items(query("/schedule/days"))).isEmpty();
    }
}
