package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.application.IssueRecorder;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 영업일 마감 운영 API(4c 설계 5.9). */
@AutoConfigureMockMvc
class OpsSettlementCloseApiTest extends IntegrationTest {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-kim_1";
    private static final String RATES = """
            [{"provider":"B","feeRate":0.02},{"provider":"A","feeRate":0.025}]""";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    IssueRecorder recorder;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    PaymentService paymentService;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions postRaw(String body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/fee-policies")).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    /** 요율은 적힌 자릿수 그대로 보내야 하므로 JSON 조각을 그대로 넣는다. */
    private ResultActions register(String version, String effectiveFrom, String rates, String reason)
            throws Exception {
        return postRaw("{\"version\":" + jsonMapper.writeValueAsString(version)
                + ",\"effectiveFrom\":" + jsonMapper.writeValueAsString(effectiveFrom)
                + ",\"rates\":" + rates
                + ",\"reason\":" + jsonMapper.writeValueAsString(reason) + "}");
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private List<Long> rowCounts() {
        return List.of(
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_policy_version", Long.class),
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_fee_rule", Long.class));
    }

    private List<Map<String, Object>> auditLogs() {
        return jdbcTemplate.queryForList("SELECT operator_id, action, target_type, target_id, before_state,"
                + " after_state FROM ops_audit_log ORDER BY id");
    }

    private void assertBadRequest(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void registersFeePolicyAndListsIt() throws Exception {
        JsonNode created = json(register("2", "2026-12-16", RATES, "요율 인상").andExpect(status().isCreated()));

        assertThat(created.get("version").asString()).isEqualTo("2");
        assertThat(created.get("effectiveFrom").asString()).isEqualTo("2026-12-16");
        assertThat(created.get("registeredBy").asString()).isEqualTo(OPERATOR);
        assertThat(created.get("reason").asString()).isEqualTo("요율 인상");
        assertThat(created.get("registeredAt").asString()).isEqualTo("2026-12-16T01:00:00Z");
        assertThat(created.get("reconciledAt").isNull()).isTrue();
        assertThat(created.get("rates").valueStream().map(rate -> rate.get("provider").asString()))
                .containsExactly("A", "B");
        assertThat(created.get("rates").get(0).get("feeRate").decimalValue()).isEqualByComparingTo("0.025");

        JsonNode listed = json(mockMvc.perform(authed(get(BASE + "/fee-policies"))).andExpect(status().isOk()));
        assertThat(listed.get("items").valueStream().map(item -> item.get("version").asString()))
                .containsExactly("1", "2");
        assertThat(listed.get("items").get(1)).isEqualTo(created);
        assertThat(listed.get("items").get(0).get("reconciledAt").isNull()).isFalse();

        assertThat(auditLogs()).containsExactly(Map.of("operator_id", OPERATOR, "action", "REGISTER_FEE_POLICY",
                "target_type", "FEE_POLICY_VERSION", "target_id", created.get("seq").asLong(),
                "before_state", "NONE", "after_state", "REGISTERED"));
    }

    @Test
    void replayIs200AndChangedContentIs409() throws Exception {
        JsonNode created = json(register("2", "2026-12-16", RATES, "처음").andExpect(status().isCreated()));

        JsonNode replayed = json(register("2", "2026-12-16", RATES, "재전송").andExpect(status().isOk()));

        assertThat(replayed).isEqualTo(created);
        register("2", "2026-12-17", RATES, "시작일 변경").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FEE_POLICY_VERSION_CONFLICT"));
        register("2", "2026-12-16", RATES.replace("0.025", "0.03"), "요율 변경").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FEE_POLICY_VERSION_CONFLICT"));
        assertThat(auditLogs()).hasSize(1);
    }

    @Test
    void rejectsMalformedRatesWithoutStoringAnything() throws Exception {
        List<Long> before = rowCounts();

        for (String rate : List.of("-0.01", "1", "1.0", "0.0000001", "0.0150000", "null", "\"abc\"")) {
            assertBadRequest(register("2", "2026-12-16", "[{\"provider\":\"A\",\"feeRate\":" + rate + "}]", "사유"));
        }
        for (String rates : List.of(
                "[]",
                "null",
                "[null]",
                "[{\"provider\":\"A\",\"feeRate\":0.01},{\"provider\":\"A\",\"feeRate\":0.02}]",
                "[{\"provider\":\"C\",\"feeRate\":0.01}]",
                "[{\"provider\":\"a\",\"feeRate\":0.01}]",
                "[{\"provider\":null,\"feeRate\":0.01}]",
                "[{\"provider\":\"A\"}]")) {
            assertBadRequest(register("2", "2026-12-16", rates, "사유"));
        }
        assertThat(rowCounts()).isEqualTo(before);
        assertThat(auditLogs()).isEmpty();

        register("2", "2026-12-16", "[{\"provider\":\"A\",\"feeRate\":1e-2}]", "사유").andExpect(status().isCreated());
        assertThat(jdbcTemplate.queryForObject("SELECT fee_rate FROM settlement_fee_rule WHERE version = '2'",
                java.math.BigDecimal.class)).hasToString("0.010000");
    }

    @Test
    void rejectsBadVersionDateAndReason() throws Exception {
        List<Long> before = rowCounts();

        for (String version : new String[] {"", "   ", "v".repeat(33), null}) {
            assertBadRequest(register(version, "2026-12-16", RATES, "사유"));
        }
        for (String date : new String[] {"2026-13-01", "2026/12/16", "", null}) {
            assertBadRequest(register("2", date, RATES, "사유"));
        }
        for (String reason : new String[] {"", "  ", "사".repeat(201), null}) {
            assertBadRequest(register("2", "2026-12-16", RATES, reason));
        }
        assertThat(rowCounts()).isEqualTo(before);

        // 길이 상한은 그대로 받는다
        register("v".repeat(32), "2026-12-16", RATES, "사".repeat(200)).andExpect(status().isCreated());
    }

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    private long save(IssueStage stage, String sourceRef, IssueType type, IssueStatus status) {
        return issues.save(ReconciliationIssue.raise(stage, sourceRef, type,
                new Verdict.Raise(status, 10_000L, 9_000L, null, "A", null), DAY, testTime.now())).id();
    }

    private ResultActions closeRaw(long id, String body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/issues/" + id + "/close"))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions close(long id, String reason, String adjustmentRef) throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("reason", reason);
        body.put("adjustmentRef", adjustmentRef);
        return closeRaw(id, jsonMapper.writeValueAsString(body));
    }

    private JsonNode query(String path) throws Exception {
        return json(mockMvc.perform(authed(get(BASE + path))).andExpect(status().isOk()));
    }

    @Test
    void closesIssueAndShowsClosureInIssueViews() throws Exception {
        long id = save(IssueStage.AUTHORIZATION, "AUTH:A:R-1", IssueType.AMOUNT_MISMATCH, IssueStatus.OPEN);
        long untouched = save(IssueStage.AUTHORIZATION, "AUTH:A:R-2", IssueType.AMOUNT_MISMATCH, IssueStatus.OPEN);
        assertThat(query("/issues/" + id).get("closures").size()).isZero();

        // adjustmentRef는 생략할 수 있다
        JsonNode closed = json(closeRaw(id, "{\"reason\":\"확인 완료\"}").andExpect(status().isOk()));

        assertThat(closed.get("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.get("resolutionRef").asString()).startsWith("CLOSURE:");
        assertThat(closed.get("closures").size()).isEqualTo(1);
        JsonNode closure = closed.get("closures").get(0);
        assertThat(closure.get("reason").asString()).isEqualTo("확인 완료");
        assertThat(closure.get("adjustmentRef").isNull()).isTrue();
        assertThat(closure.get("closedBy").asString()).isEqualTo(OPERATOR);
        assertThat(closure.get("closedAt").asString()).isEqualTo("2026-12-16T01:00:00Z");
        assertThat(query("/issues/" + id)).isEqualTo(closed);
        JsonNode listed = query("/issues?status=CLOSED");
        assertThat(listed.get("totalElements").asLong()).isEqualTo(1);
        assertThat(listed.get("items").get(0)).isEqualTo(closed);
        assertThat(query("/issues/" + untouched).get("closures").size()).isZero();
        assertThat(auditLogs()).containsExactly(Map.of("operator_id", OPERATOR, "action", "CLOSE_ISSUE",
                "target_type", "RECONCILIATION_ISSUE", "target_id", id,
                "before_state", "OPEN", "after_state", "CLOSED"));
    }

    @Test
    void issueCloseErrorCodes() throws Exception {
        long waiting = save(IssueStage.AUTHORIZATION, "AUTH:A:R-1", IssueType.AMOUNT_MISMATCH, IssueStatus.WAITING);
        long open = save(IssueStage.AUTHORIZATION, "AUTH:A:R-2", IssueType.AMOUNT_MISMATCH, IssueStatus.OPEN);

        close(waiting, "사유", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ISSUE_NOT_OPEN"));
        close(999_999, "사유", null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ISSUE_NOT_FOUND"));
        close(open, "사유", "A".repeat(64)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ADJUSTMENT_NOT_FOUND"));
        for (String reason : new String[] {"", "   ", "사".repeat(201), null}) {
            assertBadRequest(close(open, reason, null));
        }
        assertBadRequest(close(open, "사유", ""));
        assertBadRequest(close(open, "사유", "A".repeat(65)));
        assertThat(auditLogs()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM issue_closure", Long.class)).isZero();

        String emoji = "\uD83D\uDE00".repeat(200);
        JsonNode closed = json(close(open, emoji, null).andExpect(status().isOk()));
        assertThat(closed.get("closures").get(0).get("reason").asString()).isEqualTo(emoji);
        close(open, "사유", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ISSUE_NOT_OPEN"));
        assertThat(auditLogs()).hasSize(1);
    }

    @Test
    void closedIssueIsNotCountedAsUnresolvedInPayoutGroups() throws Exception {
        byte[] payouts = CsvTamper.of(("HEADER,PAYOUTS,A," + DAY + ",FINAL\n"
                + "payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8))
                .addRow(List.of("G-1", "M001", DAY.plusDays(2).toString(), "1000", "15", "KRW", "SCHEDULED"))
                .build();
        testTime.advance(Duration.ofDays(1));
        importJob.upload(SourceType.PAYOUTS, "A", DAY, payouts, "ops", "테스트");
        String ref = SourceRef.of("PAYOUT", "A", "G-1");
        long id = save(IssueStage.DEPOSIT, ref, IssueType.PAYOUT_GROSS_MISMATCH, IssueStatus.OPEN);
        save(IssueStage.DEPOSIT, ref, IssueType.NOT_DEPOSITED, IssueStatus.WAITING);
        assertThat(unresolvedIssuesOfGroup()).isEqualTo(2);

        close(id, "사유", null).andExpect(status().isOk());

        assertThat(unresolvedIssuesOfGroup()).isEqualTo(1);

        // 금액이 달라져 다시 열리면 다시 센다
        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"),
                run -> recorder.apply(IssueStage.DEPOSIT, ref, Map.of(IssueType.PAYOUT_GROSS_MISMATCH,
                        new Verdict.Raise(IssueStatus.OPEN, 10_000L, 8_000L, null, "A", null)), DAY, run));

        assertThat(unresolvedIssuesOfGroup()).isEqualTo(2);
        assertThat(query("/issues/" + id).get("closures").size()).isEqualTo(1);
    }

    private long unresolvedIssuesOfGroup() throws Exception {
        JsonNode items = query("/payout-groups?provider=A&businessDate=" + DAY).get("items");
        assertThat(items.size()).isEqualTo(1);
        return items.get(0).get("unresolvedIssues").asLong();
    }

    private ResultActions runJob(String jobType, LocalDate date, String provider) throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("jobType", jobType);
        body.put("businessDate", date.toString());
        body.put("provider", provider);
        body.put("reason", "마감");
        return mockMvc.perform(authed(post(BASE + "/jobs")).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body)));
    }

    private ResultActions uploadDeposits(LocalDate date) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/source-files")).param("type", "DEPOSITS")
                .param("source", "BANK-001").param("businessDate", date.toString()).param("reason", "입금")
                .contentType("text/csv").content(DepositFile.of("BANK-001", date).row("BT-1", "A:G-1", 100).build()));
    }

    private ResultActions abort(String id, String reason) throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("reason", reason);
        return mockMvc.perform(authed(post(BASE + "/closes/" + id + "/abort")).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body)));
    }

    private static void expectCode(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    /** 회차 행 하나를 SQL로 넣는다. */
    private long insertRun(int revision, String status) {
        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, snapshot_hash, item_count,"
                + " prepared_by, prepare_reason, prepared_at) VALUES (?, ?, ?, ?, 0, 'test', '테스트',"
                + " UTC_TIMESTAMP(6))", DAY, revision, status, "CLOSED".equals(status) ? "0".repeat(64) : null);
        return jdbcTemplate.queryForObject("SELECT id FROM settlement_run WHERE revision = ?", Long.class, revision);
    }

    private List<Map<String, Object>> runRows() {
        return jdbcTemplate.queryForList("SELECT * FROM settlement_run ORDER BY id");
    }

    @Test
    void closeSettlementJobValidation() throws Exception {
        expectCode(runJob("CLOSE_SETTLEMENT", DAY, null), 400, "INVALID_REQUEST");
        expectCode(runJob("CLOSE_SETTLEMENT", DAY.plusDays(1), null), 400, "INVALID_REQUEST");
        testTime.advance(Duration.ofDays(1));
        expectCode(runJob("CLOSE_SETTLEMENT", DAY, "A"), 400, "INVALID_REQUEST");

        assertThat(count("settlement_job_run")).isZero();
    }

    @Test
    void closeNotReadyAndInProgressCodes() throws Exception {
        testTime.advance(Duration.ofDays(1));

        ResultActions notReady = runJob("CLOSE_SETTLEMENT", DAY, null);

        expectCode(notReady, 409, "SETTLEMENT_CLOSE_NOT_READY");
        assertThat(json(notReady).get("unmet").valueStream().map(JsonNode::asString))
                .containsExactly("NO_RECONCILE_OF_DATE");
        assertThat(count("settlement_run")).isZero();

        // 채우지 못한 조건이 여럿이면 정해진 순서로 싣는다
        uploadDeposits(DAY).andExpect(status().isOk());
        assertThat(json(runJob("CLOSE_SETTLEMENT", DAY, null)).get("unmet").valueStream().map(JsonNode::asString))
                .containsExactly("NO_RECONCILE_OF_DATE", "UNRECONCILED_FILE");

        insertRun(1, "PREPARED");
        List<Long> before = List.of(count("settlement_job_run"), count("import_file"), count("acquisition_request"),
                count("reconciliation_issue"));

        expectCode(runJob("SUBMIT_ACQUISITION", DAY, "A"), 409, "SETTLEMENT_CLOSE_IN_PROGRESS");
        expectCode(runJob("IMPORT_PAYOUTS", DAY, "A"), 409, "SETTLEMENT_CLOSE_IN_PROGRESS");
        expectCode(uploadDeposits(DAY), 409, "SETTLEMENT_CLOSE_IN_PROGRESS");
        expectCode(runJob("RECONCILE", DAY, null), 409, "SETTLEMENT_CLOSE_IN_PROGRESS");
        expectCode(runJob("CLOSE_SETTLEMENT", DAY.minusDays(1), null), 409, "SETTLEMENT_CLOSE_IN_PROGRESS");

        assertThat(List.of(count("settlement_job_run"), count("import_file"), count("acquisition_request"),
                count("reconciliation_issue"))).isEqualTo(before);
    }

    @Test
    void abortOfUnknownOrFinishedRunIsNotServerError() throws Exception {
        long closed = insertRun(1, "CLOSED");
        long aborted = insertRun(2, "ABORTED");
        long prepared = insertRun(3, "PREPARED");
        List<Map<String, Object>> before = runRows();

        for (String unknown : new String[] {"0", "999999"}) {
            expectCode(abort(unknown, "사유"), 404, "SETTLEMENT_CLOSE_NOT_FOUND");
        }
        expectCode(abort(Long.toString(closed), "사유"), 409, "SETTLEMENT_CLOSE_NOT_ABORTABLE");
        expectCode(abort(Long.toString(aborted), "사유"), 409, "SETTLEMENT_CLOSE_NOT_ABORTABLE");
        assertBadRequest(abort("abc", "사유"));
        for (String reason : new String[] {"", "  ", "사".repeat(201), null}) {
            assertBadRequest(abort(Long.toString(prepared), reason));
        }
        // 그 영업일의 마감이 도는 동안에는 포기할 수 없다
        runner.run(new JobRequest(JobType.CLOSE_SETTLEMENT, DAY, "*", "ops", "테스트"), run -> {
            try {
                expectCode(abort(Long.toString(prepared), "사유"), 409, "SETTLEMENT_JOB_RUNNING");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(runRows()).isEqualTo(before);
        assertThat(auditLogs()).isEmpty();

        JsonNode response = json(abort(Long.toString(prepared), "다시 준비").andExpect(status().isOk()));

        assertThat(response).isEqualTo(jsonMapper.readTree("{\"id\":" + prepared + ",\"businessDate\":\"" + DAY
                + "\",\"revision\":3,\"status\":\"ABORTED\"}"));
        assertThat(jdbcTemplate.queryForMap("SELECT status, aborted_by, abort_reason FROM settlement_run WHERE id = ?",
                prepared)).isEqualTo(Map.of("status", "ABORTED", "aborted_by", OPERATOR, "abort_reason", "다시 준비"));
        assertThat(auditLogs()).containsExactly(Map.of("operator_id", OPERATOR, "action", "ABORT_SETTLEMENT_CLOSE",
                "target_type", "SETTLEMENT_RUN", "target_id", prepared,
                "before_state", "PREPARED", "after_state", "ABORTED"));
    }

    // ---- 조정 ----

    /** A에 한 건을 결제·청구·적재·대사하고 그 지급 그룹 ID를 준다. 마감은 하지 않는다. */
    private String reconciledGroupOfA() {
        testOrders.create("O-1", Channel.ONLINE, 80_000);
        paymentService.pay(new PayCommand("PAY-O-1", "O-1", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve"));
        submitJob.run(DAY, "A", "ops", "테스트");
        testTime.advance(Duration.ofDays(1));
        // 지급 예정 파일을 먼저 받아야 그 뒤의 매입 결과 파일이 FINAL이다
        byte[] payouts = mockGateway.settlementFile("payouts", DAY);
        importJob.upload(SourceType.TRANSACTIONS, "A", DAY, mockGateway.settlementFile("transactions", DAY), "ops",
                "테스트");
        importJob.upload(SourceType.ACQUISITIONS, "A", DAY, mockGateway.settlementFile("acquisitions", DAY), "ops",
                "테스트");
        importJob.upload(SourceType.PAYOUTS, "A", DAY, payouts, "ops", "테스트");
        reconcileJob.run(DAY, "ops", "테스트");
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record", String.class);
    }

    private void closeDay() throws Exception {
        runJob("CLOSE_SETTLEMENT", DAY, null).andExpect(status().isOk());
    }

    private String closedGroupOfA() throws Exception {
        String groupId = reconciledGroupOfA();
        closeDay();
        return groupId;
    }

    private static Map<String, Object> adjustmentBody(String ref, String groupId, Object amount, String reason) {
        Map<String, Object> body = new HashMap<>();
        body.put("adjustmentRef", ref);
        body.put("provider", "A");
        body.put("payoutGroupId", groupId);
        body.put("amount", amount);
        body.put("reason", reason);
        return body;
    }

    private ResultActions adjustRaw(String body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/adjustments")).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions adjust(Map<String, Object> body) throws Exception {
        return adjustRaw(jsonMapper.writeValueAsString(body));
    }

    private JsonNode adjustmentsOf(String groupId) throws Exception {
        return json(mockMvc.perform(authed(get(BASE + "/adjustments")).param("provider", "A")
                .param("payoutGroupId", groupId)).andExpect(status().isOk()));
    }

    @Test
    void recordsAdjustmentAndListsItWithItsRun() throws Exception {
        String groupId = closedGroupOfA();
        String acquisitionId = jdbcTemplate.queryForObject(
                "SELECT external_acquisition_id FROM acquisition_record", String.class);
        assertThat(adjustmentsOf(groupId).get("total").asLong()).isZero();

        JsonNode first = json(adjust(adjustmentBody("ADJ-1", groupId, -100, "입금 차이"))
                .andExpect(status().isCreated()));
        Map<String, Object> lineBody = adjustmentBody("ADJ-2", groupId, 500, "원거래 정정");
        lineBody.put("externalAcquisitionId", acquisitionId);
        JsonNode second = json(adjust(lineBody).andExpect(status().isCreated()));

        assertThat(first.get("adjustmentRef").asString()).isEqualTo("ADJ-1");
        assertThat(first.get("provider").asString()).isEqualTo("A");
        assertThat(first.get("payoutGroupId").asString()).isEqualTo(groupId);
        assertThat(first.get("externalAcquisitionId").isNull()).isTrue();
        assertThat(first.get("amount").asLong()).isEqualTo(-100);
        assertThat(first.get("reason").asString()).isEqualTo("입금 차이");
        assertThat(first.get("createdBy").asString()).isEqualTo(OPERATOR);
        assertThat(first.get("createdAt").asString()).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(first.get("includedIn").isNull()).isTrue();
        assertThat(second.get("externalAcquisitionId").asString()).isEqualTo(acquisitionId);

        JsonNode pending = adjustmentsOf(groupId);
        assertThat(pending.get("total").asLong()).isEqualTo(2);
        assertThat(pending.get("page").asInt()).isZero();
        assertThat(pending.get("size").asInt()).isEqualTo(20);
        // 최근 것부터다
        assertThat(pending.get("items").get(0)).isEqualTo(second);
        assertThat(pending.get("items").get(1)).isEqualTo(first);
        assertThat(query("/adjustments?page=1&size=1").get("items").get(0)).isEqualTo(first);
        assertThat(query("/adjustments?page=1&size=1").get("total").asLong()).isEqualTo(2);

        closeDay();

        long runId = jdbcTemplate.queryForObject("SELECT id FROM settlement_run WHERE revision = 2", Long.class);
        JsonNode included = adjustmentsOf(groupId).get("items").get(1).get("includedIn");
        assertThat(included).isEqualTo(jsonMapper.readTree("{\"settlementRunId\":" + runId + ",\"businessDate\":\""
                + DAY + "\",\"revision\":2,\"status\":\"CLOSED\"}"));
        assertThat(query("/adjustments").get("items").get(1).get("includedIn")).isEqualTo(included);
        assertThat(auditLogs()).containsExactly(recordedLog(first), recordedLog(second));
    }

    private static Map<String, Object> recordedLog(JsonNode adjustment) {
        return Map.of("operator_id", OPERATOR, "action", "RECORD_ADJUSTMENT", "target_type", "SETTLEMENT_ADJUSTMENT",
                "target_id", adjustment.get("id").asLong(), "before_state", "NONE", "after_state", "RECORDED");
    }

    @Test
    void adjustmentReplayIs200AndChangedIs409() throws Exception {
        String groupId = closedGroupOfA();
        JsonNode created = json(adjust(adjustmentBody("ADJ-1", groupId, -100, "사유"))
                .andExpect(status().isCreated()));

        JsonNode replayed = json(adjust(adjustmentBody("ADJ-1", groupId, -100, "사유")).andExpect(status().isOk()));

        assertThat(replayed).isEqualTo(created);
        expectCode(adjust(adjustmentBody("ADJ-1", groupId, -101, "사유")), 409, "ADJUSTMENT_REF_CONFLICT");
        expectCode(adjust(adjustmentBody("ADJ-1", groupId, -100, "다른 사유")), 409, "ADJUSTMENT_REF_CONFLICT");
        assertThat(count("settlement_adjustment")).isEqualTo(1);
        assertThat(auditLogs()).containsExactly(recordedLog(created));
    }

    @Test
    void concurrentSameRefAdjustmentsCreateOne() throws Exception {
        String groupId = closedGroupOfA();
        Map<String, Object> body = adjustmentBody("ADJ-1", groupId, -100, "사유");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return adjust(body).andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(List.of(futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 200);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(count("settlement_adjustment")).isEqualTo(1);
        assertThat(auditLogs()).extracting(log -> log.get("action")).containsExactly("RECORD_ADJUSTMENT");
    }

    @Test
    void rejectsMalformedAmountsAndAcceptsLongMin() throws Exception {
        String groupId = closedGroupOfA();
        String prefix = "{\"adjustmentRef\":\"ADJ-1\",\"provider\":\"A\",\"payoutGroupId\":"
                + jsonMapper.writeValueAsString(groupId) + ",\"reason\":\"사유\"";

        for (String amount : List.of("0", "1.5", "9223372036854775808", "-9223372036854775809", "null")) {
            assertBadRequest(adjustRaw(prefix + ",\"amount\":" + amount + "}"));
        }
        assertBadRequest(adjustRaw(prefix + "}"));
        assertThat(count("settlement_adjustment")).isZero();
        assertThat(auditLogs()).isEmpty();

        JsonNode created = json(adjustRaw(prefix + ",\"amount\":-9223372036854775808}")
                .andExpect(status().isCreated()));

        assertThat(created.get("amount").asLong()).isEqualTo(Long.MIN_VALUE);
        closeDay();
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
    }

    @Test
    void adjustmentValidationAndNotFound() throws Exception {
        String groupId = reconciledGroupOfA();
        // 마감되지 않은 그룹
        expectCode(adjust(adjustmentBody("ADJ-1", groupId, -100, "사유")), 404, "SETTLEMENT_ITEM_NOT_FOUND");
        assertThat(adjustmentsOf(groupId).get("items").size()).isZero();
        closeDay();

        for (String ref : new String[] {"", "   ", "r".repeat(65), null}) {
            assertBadRequest(adjust(adjustmentBody(ref, groupId, -100, "사유")));
        }
        for (String reason : new String[] {"", "  ", "사".repeat(201), null}) {
            assertBadRequest(adjust(adjustmentBody("ADJ-1", groupId, -100, reason)));
        }
        for (String id : new String[] {"", "g".repeat(65), null}) {
            assertBadRequest(adjust(adjustmentBody("ADJ-1", id, -100, "사유")));
        }
        for (String provider : new String[] {"C", "a", null}) {
            Map<String, Object> body = adjustmentBody("ADJ-1", groupId, -100, "사유");
            body.put("provider", provider);
            assertBadRequest(adjust(body));
        }
        for (String acquisitionId : new String[] {"", "x".repeat(65)}) {
            Map<String, Object> body = adjustmentBody("ADJ-1", groupId, -100, "사유");
            body.put("externalAcquisitionId", acquisitionId);
            assertBadRequest(adjust(body));
        }
        Map<String, Object> unknownLine = adjustmentBody("ADJ-1", groupId, -100, "사유");
        unknownLine.put("externalAcquisitionId", "NONE");
        expectCode(adjust(unknownLine), 404, "SETTLEMENT_ITEM_NOT_FOUND");

        for (String path : new String[] {"/adjustments?provider=A", "/adjustments?payoutGroupId=G-1",
                "/adjustments?provider=C&payoutGroupId=G-1", "/adjustments?provider=A&payoutGroupId=",
                "/adjustments?page=-1", "/adjustments?size=0", "/adjustments?size=101"}) {
            assertBadRequest(mockMvc.perform(authed(get(BASE + path))));
        }
        assertThat(count("settlement_adjustment")).isZero();
        assertThat(auditLogs()).isEmpty();

        // 길이 상한은 그대로 받는다
        adjust(adjustmentBody("r".repeat(64), groupId, 1, "사".repeat(200))).andExpect(status().isCreated());
    }

    @Test
    void adjustmentRefAndReasonWithOddCharactersRoundTrip() throws Exception {
        String groupId = closedGroupOfA();
        String reason = "첫 줄\n둘째 줄\r\uD83D\uDE00 | \\";

        JsonNode created = json(adjust(adjustmentBody("ADJ:1|x", groupId, -100, reason))
                .andExpect(status().isCreated()));

        assertThat(created.get("adjustmentRef").asString()).isEqualTo("ADJ:1|x");
        assertThat(created.get("reason").asString()).isEqualTo(reason);
        assertThat(adjustmentsOf(groupId).get("items").get(0)).isEqualTo(created);
        closeDay();
        assertThat(adjustmentsOf(groupId).get("items").get(0).get("includedIn").get("status").asString())
                .isEqualTo("CLOSED");
        assertThat(jdbcTemplate.queryForObject("SELECT source_ref FROM settlement_item WHERE kind = 'ADJUSTMENT'",
                String.class)).isEqualTo(SourceRef.of("ADJ", "ADJ:1|x"));
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
    }

    @Test
    void closingIssueWithAdjustmentShowsRefInIssueViews() throws Exception {
        String groupId = closedGroupOfA();
        adjust(adjustmentBody("ADJ-1", groupId, -100, "입금 차이")).andExpect(status().isCreated());
        long id = save(IssueStage.AUTHORIZATION, "AUTH:A:R-1", IssueType.AMOUNT_MISMATCH, IssueStatus.OPEN);

        JsonNode closed = json(close(id, "조정으로 처리", "ADJ-1").andExpect(status().isOk()));

        assertThat(closed.get("closures").get(0).get("adjustmentRef").asString()).isEqualTo("ADJ-1");
        assertThat(query("/issues/" + id).get("closures").get(0).get("adjustmentRef").asString())
                .isEqualTo("ADJ-1");
        assertThat(query("/issues?status=CLOSED").get("items").get(0).get("closures").get(0).get("adjustmentRef")
                .asString()).isEqualTo("ADJ-1");
    }
}
