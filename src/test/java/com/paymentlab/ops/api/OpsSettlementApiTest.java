package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.ops.application.OpsException;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.ops.application.OpsSettlementService;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.MutableClock;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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

/** 정산 운영 API(설계 5.9): 작업 실행, 원천 업로드, 이슈·실행 조회. 작업 빈은 실제 것을 돌린다. */
@AutoConfigureMockMvc
// 거래 몇 건이면 상한을 넘도록 작게 둔다. 1건짜리 파일은 통과한다
@TestPropertySource(properties = "settlement.import.max-file-bytes=600B")
class OpsSettlementApiTest extends IntegrationTest {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-kim_1";
    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    MutableClock clock;
    @Autowired
    OpsSettlementService service;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SettlementHooks hooks;

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private static Map<String, Object> jobBody(String jobType, Object businessDate, String provider, String reason) {
        Map<String, Object> body = new HashMap<>();
        body.put("jobType", jobType);
        body.put("businessDate", businessDate == null ? null : businessDate.toString());
        body.put("provider", provider);
        body.put("reason", reason);
        return body;
    }

    private ResultActions postJob(Map<String, Object> body) throws Exception {
        return mockMvc.perform(authed(post(BASE + "/jobs")).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body)));
    }

    private ResultActions runJob(String jobType, LocalDate businessDate, String provider) throws Exception {
        return postJob(jobBody(jobType, businessDate, provider, "수동 실행"));
    }

    /** null인 파라미터는 보내지 않는다. */
    private ResultActions upload(String type, String source, Object businessDate, String reason, byte[] content)
            throws Exception {
        MockHttpServletRequestBuilder request = authed(post(BASE + "/source-files"))
                .contentType("text/csv").content(content);
        Map<String, Object> params = new HashMap<>();
        params.put("type", type);
        params.put("source", source);
        params.put("businessDate", businessDate);
        params.put("reason", reason);
        params.forEach((name, value) -> {
            if (value != null) {
                request.queryParam(name, value.toString());
            }
        });
        return mockMvc.perform(request);
    }

    private ResultActions query(String path) throws Exception {
        return mockMvc.perform(authed(get(BASE + path)));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return jsonMapper.readTree(result.andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }

    private List<String> texts(JsonNode page, String field) {
        return page.get("items").valueStream().map(item -> item.get(field).asString()).toList();
    }

    private long count(String sql) {
        return jdbcTemplate.queryForObject(sql, Long.class);
    }

    private long runCount() {
        return count("SELECT COUNT(*) FROM settlement_job_run");
    }

    private void assertNoRows() {
        assertThat(runCount()).isZero();
        assertThat(count("SELECT COUNT(*) FROM import_file")).isZero();
    }

    private void expectInvalid(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private void authorize(String requestId) {
        assertThat(mockGateway.authorizeStatus(requestId, 10_000, "mock-approve", testTime.now())).isEqualTo(200);
    }

    /** DAY에 승인 한 건을 남기고 DAY가 끝난 시각으로 옮긴 뒤 그 거래 내역 파일을 받는다. */
    private byte[] transactionFileOfDay() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        return mockGateway.settlementFile("transactions", DAY);
    }

    @Test
    void runsEachJobTypeAndReturnsSummary() throws Exception {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        runJob("SUBMIT_ACQUISITION", DAY, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("SUBMIT_ACQUISITION"))
                .andExpect(jsonPath("$.businessDate").value(DAY.toString()))
                .andExpect(jsonPath("$.scope").value("A"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.runId").isNumber())
                .andExpect(jsonPath("$.counts.accepted").value(0));
        runJob("IMPORT_TRANSACTIONS", DAY, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.files").value(2))
                .andExpect(jsonPath("$.counts.inserted").value(1));
        runJob("IMPORT_ACQUISITIONS", DAY, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.files").value(2));
        // 대사는 결제사를 받지 않으며 오늘 영업일도 받는다
        runJob("RECONCILE", NEXT_DAY, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("*"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT triggered_by FROM settlement_job_run", String.class))
                .containsExactly(OPERATOR);
        assertThat(runCount()).isEqualTo(4);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void uploadLoadsFileAndReportsCounts() throws Exception {
        byte[] file = transactionFileOfDay();

        upload("TRANSACTIONS", "A", DAY, "파일 직접 적재", file)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("IMPORT_TRANSACTIONS"))
                .andExpect(jsonPath("$.scope").value("A"))
                .andExpect(jsonPath("$.counts.inserted").value(1))
                .andExpect(jsonPath("$.counts.duplicates").value(0))
                .andExpect(jsonPath("$.counts.conflicts").value(0));
        upload("ACQUISITIONS", "A", DAY, "파일 직접 적재", mockGateway.settlementFile("acquisitions", DAY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("IMPORT_ACQUISITIONS"))
                .andExpect(jsonPath("$.counts.inserted").value(0));

        assertThat(count("SELECT COUNT(*) FROM import_file WHERE status = 'LOADED'")).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT imported_by FROM import_file", String.class))
                .containsExactly(OPERATOR);
    }

    @Test
    void rejectedUploadIs400WithReason() throws Exception {
        String file = new String(transactionFileOfDay(), StandardCharsets.UTF_8);
        byte[] broken = file.replace("TRAILER,1,", "TRAILER,2,").getBytes(StandardCharsets.UTF_8);

        upload("TRANSACTIONS", "A", DAY, "파일 직접 적재", broken)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"))
                .andExpect(jsonPath("$.reason").value("ROW_COUNT_MISMATCH"));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_file", String.class)).isEqualTo("REJECTED");
    }

    @Test
    void runningJobIs409() throws Exception {
        byte[] file = transactionFileOfDay();
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                // 적재가 도는 동안 같은 작업과 대사는 시작하지 못한다
                for (ResultActions result : List.of(runJob("IMPORT_TRANSACTIONS", DAY, "A"),
                        runJob("RECONCILE", DAY, null), upload("TRANSACTIONS", "A", DAY, "겹친 적재", file))) {
                    result.andExpect(status().isConflict())
                            .andExpect(jsonPath("$.code").value("SETTLEMENT_JOB_RUNNING"));
                }
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        upload("TRANSACTIONS", "A", DAY, "파일 직접 적재", file).andExpect(status().isOk());

        assertThat(checked).isTrue();
        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    void unfinishedDateIs400BeforeCallingMock() throws Exception {
        for (String jobType : List.of("IMPORT_TRANSACTIONS", "IMPORT_ACQUISITIONS")) {
            expectInvalid(runJob(jobType, DAY, "A"));
        }

        verify(settlementGateway, never()).download(anyString(), anyString(), any(), anyLong());
        assertNoRows();
    }

    @Test
    void mockRefusalIs502AndRunIsFailed() throws Exception {
        // 앱 시계만 앞서 있어 앱 검증은 통과하고 Mock은 DAY가 끝나지 않았다고 거부한다
        clock.set(testTime.now().plus(Duration.ofDays(1)));

        runJob("IMPORT_TRANSACTIONS", DAY, "A")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_SOURCE_UNAVAILABLE"));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run", String.class))
                .isEqualTo("FAILED");
        assertThat(count("SELECT COUNT(*) FROM import_file WHERE business_date = '" + DAY + "'")).isZero();
    }

    @Test
    void earliestBusinessDateKeepsPreviousDayStorable() {
        // 내려받기 작업은 전일 파일도 받으므로 하한의 전일이 시각 하한(1582-10-15)이다
        assertThat(OpsSettlementService.parseDate("1582-10-16")).isEqualTo(LocalDate.of(1582, 10, 16));
        assertThatThrownBy(() -> OpsSettlementService.parseDate("1582-10-15")).isInstanceOf(OpsException.class);
    }

    @Test
    void invalidRequestsAre400WithoutRows() throws Exception {
        LocalDate past = DAY.minusDays(1);
        List<Map<String, Object>> bodies = List.of(
                jobBody("RECONCILE", past, null, null),
                jobBody("RECONCILE", past, null, "  "),
                jobBody("RECONCILE", past, null, "가".repeat(201)),
                jobBody(null, past, null, "사유"),
                jobBody("PAYOUT", past, null, "사유"),
                jobBody("RECONCILE", null, null, "사유"),
                jobBody("RECONCILE", "2026-13-01", null, "사유"),
                jobBody("RECONCILE", "20261215", null, "사유"),
                jobBody("RECONCILE", "+12026-12-15", null, "사유"),
                jobBody("RECONCILE", "1582-10-15", null, "사유"),
                jobBody("RECONCILE", NEXT_DAY, null, "사유"),
                jobBody("RECONCILE", past, "A", "사유"),
                jobBody("RECONCILE", past, "", "사유"),
                jobBody("SUBMIT_ACQUISITION", DAY, "A", "사유"),
                jobBody("SUBMIT_ACQUISITION", NEXT_DAY, "A", "사유"),
                jobBody("IMPORT_TRANSACTIONS", DAY, "A", "사유"),
                jobBody("IMPORT_ACQUISITIONS", NEXT_DAY, "A", "사유"),
                jobBody("SUBMIT_ACQUISITION", past, null, "사유"),
                jobBody("IMPORT_TRANSACTIONS", past, null, "사유"));
        for (Map<String, Object> body : bodies) {
            expectInvalid(postJob(body));
        }
        expectInvalid(mockMvc.perform(authed(post(BASE + "/jobs")).contentType(MediaType.APPLICATION_JSON)
                .content("{")));

        byte[] content = "x".getBytes(StandardCharsets.UTF_8);
        expectInvalid(upload(null, "A", past, "사유", content));
        expectInvalid(upload("UNKNOWN", "A", past, "사유", content));
        expectInvalid(upload("TRANSACTIONS", null, past, "사유", content));
        expectInvalid(upload("TRANSACTIONS", "A", null, "사유", content));
        expectInvalid(upload("TRANSACTIONS", "A", "어제", "사유", content));
        expectInvalid(upload("TRANSACTIONS", "A", DAY, "사유", content));
        expectInvalid(upload("TRANSACTIONS", "A", NEXT_DAY, "사유", content));
        expectInvalid(upload("TRANSACTIONS", "A", past, null, content));
        expectInvalid(upload("TRANSACTIONS", "A", past, " ", content));
        expectInvalid(upload("TRANSACTIONS", "A", past, "a".repeat(201), content));

        for (String path : List.of("/job-runs?page=-1", "/job-runs?size=0", "/job-runs?size=101",
                "/job-runs?page=2147483647&size=100", "/job-runs?jobType=PAYOUT", "/job-runs?status=DONE",
                "/job-runs?status=", "/job-runs?businessDate=2026-1-1", "/issues?page=-1", "/issues?size=0",
                "/issues?size=101", "/issues?stage=PAYOUT", "/issues?issueType=NOPE", "/issues?status=",
                "/issues?handling=SEMI", "/issues?provider=", "/issues?from=2026-13-01", "/issues?to=",
                "/issues?from=2026-12-16&to=2026-12-15", "/issues/abc")) {
            expectInvalid(query(path));
        }
        assertNoRows();

        // 경계값은 받는다
        postJob(jobBody("RECONCILE", past, null, "가".repeat(200))).andExpect(status().isOk());
        query("/job-runs?size=100").andExpect(status().isOk());
        query("/issues?size=1&from=2026-12-16&to=2026-12-16").andExpect(status().isOk());
    }

    @Test
    void unknownProviderIs400WithoutRows() throws Exception {
        LocalDate past = DAY.minusDays(1);
        for (String jobType : List.of("SUBMIT_ACQUISITION", "IMPORT_TRANSACTIONS", "IMPORT_ACQUISITIONS")) {
            for (String provider : List.of("C", "a", "", "*")) {
                expectInvalid(runJob(jobType, past, provider));
            }
        }
        byte[] content = "x".getBytes(StandardCharsets.UTF_8);
        for (String source : List.of("C", "a", "", "*")) {
            expectInvalid(upload("TRANSACTIONS", source, past, "사유", content));
        }

        assertNoRows();
    }

    @Test
    void oversizedOrEmptyUploadIs400() throws Exception {
        LocalDate past = DAY.minusDays(1);

        upload("TRANSACTIONS", "A", past, "사유", new byte[601])
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"))
                .andExpect(jsonPath("$.reason").value("TOO_LARGE"));
        expectInvalid(upload("TRANSACTIONS", "A", past, "사유", new byte[0]));
        // 상한을 넘는 본문은 상한 + 1바이트까지만 읽는다
        ByteArrayInputStream body = new ByteArrayInputStream(new byte[10_000]);
        assertThatThrownBy(() -> service.upload("TRANSACTIONS", "A", past.toString(), "사유", body, OPERATOR))
                .isInstanceOf(SourceFileRejectedException.class);
        assertThat(body.available()).isEqualTo(10_000 - 601);
        assertNoRows();

        // 상한과 같은 크기는 크기로는 거부하지 않는다
        upload("TRANSACTIONS", "A", past, "사유", new byte[600])
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("HEADER_MISMATCH"));
    }

    @Test
    void oversizedDownloadIs400NotBadGateway() throws Exception {
        testTime.advance(Duration.ofDays(1));
        for (int i = 0; i < 10; i++) {
            authorize("BIG-" + i);
        }
        testTime.advance(Duration.ofDays(1));

        runJob("IMPORT_TRANSACTIONS", NEXT_DAY, "A")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"))
                .andExpect(jsonPath("$.reason").value("TOO_LARGE"));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run", String.class))
                .isEqualTo("FAILED");
    }

    @Test
    void issuesAreFilteredAndExposeSourceRefAndHandling() throws Exception {
        // 내부에 없는 승인(INTERNAL_MISSING, AUTO)과 금액이 다른 재적재(SOURCE_CONFLICT, MANUAL)를 만든다
        byte[] file = transactionFileOfDay();
        upload("TRANSACTIONS", "A", DAY, "원본", file).andExpect(status().isOk());
        upload("TRANSACTIONS", "A", DAY, "변조본", CsvTamper.of(file).replace(row -> true,
                row -> List.of(row.get(0), row.get(1), row.get(2), row.get(3), "9000", row.get(5))).build())
                .andExpect(jsonPath("$.counts.conflicts").value(1));
        runJob("RECONCILE", DAY, null).andExpect(status().isOk());
        runJob("RECONCILE", DAY.minusDays(1), null).andExpect(status().isOk());
        long total = count("SELECT COUNT(*) FROM reconciliation_issue");

        JsonNode all = json(query("/issues?size=100"));
        assertThat(all.get("totalElements").asLong()).isEqualTo(total);
        List<Long> ids = all.get("items").valueStream().map(item -> item.get("id").asLong()).toList();
        assertThat(ids).hasSize((int) total).isSortedAccordingTo((a, b) -> Long.compare(b, a));

        JsonNode manual = json(query("/issues?handling=MANUAL"));
        assertThat(texts(manual, "issueType")).containsExactly("SOURCE_CONFLICT");
        JsonNode conflict = manual.get("items").get(0);
        assertThat(conflict.get("sourceRef").asString()).startsWith("SRC:TRANSACTIONS:A:AUTH:");
        assertThat(conflict.get("handling").asString()).isEqualTo("MANUAL");
        assertThat(conflict.get("stage").asString()).isEqualTo("AUTHORIZATION");
        assertThat(conflict.get("status").asString()).isEqualTo("OPEN");
        assertThat(conflict.get("expectedAmount").asLong()).isEqualTo(10_000);
        assertThat(conflict.get("actualAmount").asLong()).isEqualTo(9_000);
        assertThat(conflict.get("difference").asLong()).isEqualTo(-1_000);
        assertThat(conflict.get("provider").asString()).isEqualTo("A");
        assertThat(conflict.get("businessDate").asString()).isEqualTo(DAY.toString());
        assertThat(conflict.get("paymentId").isNull()).isTrue();
        assertThat(conflict.get("resolvedAt").isNull()).isTrue();
        assertThat(conflict.get("firstSeenAt").asString()).isNotBlank();
        assertThat(conflict.get("lastSeenAt").asString()).isNotBlank();

        JsonNode auto = json(query("/issues?handling=AUTO&size=100"));
        assertThat(texts(auto, "handling")).containsOnly("AUTO");
        assertThat(auto.get("totalElements").asLong()).isEqualTo(total - 1);
        assertThat(texts(auto, "sourceRef")).contains("AUTH:A:R-1");

        assertThat(texts(json(query("/issues?issueType=INTERNAL_MISSING")), "sourceRef"))
                .containsExactly("AUTH:A:R-1");
        assertThat(json(query("/issues?issueType=INTERNAL_MISSING&handling=MANUAL")).get("totalElements").asLong())
                .isZero();
        assertThat(texts(json(query("/issues?stage=AUTHORIZATION&size=100")), "stage"))
                .isNotEmpty().containsOnly("AUTHORIZATION");
        assertThat(texts(json(query("/issues?status=WAITING&size=100")), "status")).containsOnly("WAITING");
        assertThat(json(query("/issues?status=RESOLVED")).get("totalElements").asLong()).isZero();
        assertThat(texts(json(query("/issues?provider=B&size=100")), "provider")).isNotEmpty().containsOnly("B");

        String previous = DAY.minusDays(1).toString();
        assertThat(texts(json(query("/issues?to=" + previous + "&size=100")), "businessDate"))
                .isNotEmpty().containsOnly(previous);
        assertThat(texts(json(query("/issues?from=" + DAY + "&size=100")), "businessDate"))
                .isNotEmpty().containsOnly(DAY.toString());
        assertThat(json(query("/issues?from=" + previous + "&to=" + DAY)).get("totalElements").asLong())
                .isEqualTo(total);

        JsonNode second = json(query("/issues?page=1&size=1"));
        assertThat(second.get("page").asInt()).isEqualTo(1);
        assertThat(second.get("size").asInt()).isEqualTo(1);
        assertThat(second.get("items").get(0).get("id").asLong()).isEqualTo(ids.get(1));

        assertThat(json(query("/issues/" + conflict.get("id").asLong()))).isEqualTo(conflict);
    }

    @Test
    void unknownIssueIs404() throws Exception {
        query("/issues/999999")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ISSUE_NOT_FOUND"));
    }

    @Test
    void jobRunsListShowsOperatorReasonAndSummary() throws Exception {
        testTime.advance(Duration.ofDays(1));
        postJob(jobBody("IMPORT_TRANSACTIONS", DAY, "A", "첫 적재")).andExpect(status().isOk());
        testTime.advance(Duration.ofMinutes(1));
        postJob(jobBody("RECONCILE", NEXT_DAY, null, "대사")).andExpect(status().isOk());
        testTime.advance(Duration.ofMinutes(1));
        // Mock만 되돌려 내려받기를 실패시킨다
        mockGateway.setClock(testTime.now().minus(Duration.ofDays(1)));
        postJob(jobBody("IMPORT_TRANSACTIONS", DAY, "A", "다시 적재")).andExpect(status().isBadGateway());

        JsonNode all = json(query("/job-runs"));
        assertThat(all.get("totalElements").asLong()).isEqualTo(3);
        assertThat(all.get("page").asInt()).isZero();
        assertThat(all.get("size").asInt()).isEqualTo(20);
        assertThat(texts(all, "reason")).containsExactly("다시 적재", "대사", "첫 적재");

        JsonNode first = all.get("items").get(2);
        assertThat(first.get("id").isNumber()).isTrue();
        assertThat(first.get("jobType").asString()).isEqualTo("IMPORT_TRANSACTIONS");
        assertThat(first.get("businessDate").asString()).isEqualTo(DAY.toString());
        assertThat(first.get("scope").asString()).isEqualTo("A");
        assertThat(first.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(first.get("triggeredBy").asString()).isEqualTo(OPERATOR);
        assertThat(first.get("summary").get("files").asLong()).isEqualTo(2);
        assertThat(first.get("startedAt").asString()).isNotBlank();
        assertThat(first.get("finishedAt").asString()).isNotBlank();

        assertThat(texts(json(query("/job-runs?status=FAILED")), "reason")).containsExactly("다시 적재");
        assertThat(texts(json(query("/job-runs?jobType=RECONCILE")), "reason")).containsExactly("대사");
        assertThat(texts(json(query("/job-runs?businessDate=" + DAY)), "reason"))
                .containsExactly("다시 적재", "첫 적재");
        assertThat(texts(json(query("/job-runs?jobType=IMPORT_TRANSACTIONS&status=SUCCEEDED&businessDate=" + DAY)),
                "reason")).containsExactly("첫 적재");
        assertThat(texts(json(query("/job-runs?page=1&size=2")), "reason")).containsExactly("첫 적재");
    }

    @Test
    void importPayoutsJobRunsAndImportDepositsJobIs400() throws Exception {
        testTime.advance(Duration.ofDays(1));

        runJob("IMPORT_PAYOUTS", DAY, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("IMPORT_PAYOUTS"))
                .andExpect(jsonPath("$.counts.files").value(2));
        for (String provider : new String[] {null, "A", "BANK-001"}) {
            expectInvalid(runJob("IMPORT_DEPOSITS", DAY, provider));
        }

        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    void depositUploadAcceptsTodayAndRejectsFuture() throws Exception {
        expectInvalid(upload("DEPOSITS", "BANK-001", NEXT_DAY, "입금",
                DepositFile.of("BANK-001", NEXT_DAY).row("BT-1", "A:G-1", 100).build()));
        assertNoRows();

        upload("DEPOSITS", "BANK-001", DAY, "입금", DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("IMPORT_DEPOSITS"))
                .andExpect(jsonPath("$.scope").value("BANK-001"))
                .andExpect(jsonPath("$.counts.inserted").value(1));
    }

    @Test
    void depositSourceMustMatchAccountRefExactly() throws Exception {
        for (String source : new String[] {"bank-001", " BANK-001", "BANK-001 ", "BANK-002", "A", "", null}) {
            expectInvalid(upload("DEPOSITS", source, DAY, "입금",
                    DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build()));
        }

        assertNoRows();
    }

    @Test
    void payoutUploadFollowsProviderRules() throws Exception {
        LocalDate past = DAY.minusDays(1);
        byte[] content = mockGateway.settlementFile("payouts", past);
        for (String source : List.of("C", "a", "BANK-001")) {
            expectInvalid(upload("PAYOUTS", source, past, "사유", content));
        }
        expectInvalid(upload("PAYOUTS", "A", DAY, "사유", content));
        expectInvalid(upload("PAYOUTS", "A", NEXT_DAY, "사유", content));
        assertNoRows();

        upload("PAYOUTS", "A", past, "사유", content)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("IMPORT_PAYOUTS"));
    }

    @Test
    void settlementApiRequiresOpsToken() throws Exception {
        List<MockHttpServletRequestBuilder> requests = List.of(
                post(BASE + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(jobBody("RECONCILE", DAY, null, "사유"))),
                post(BASE + "/source-files?type=TRANSACTIONS&source=A&businessDate=2026-12-15&reason=x")
                        .contentType("text/csv").content("x"),
                get(BASE + "/job-runs"),
                get(BASE + "/issues"),
                get(BASE + "/issues/1"));
        for (MockHttpServletRequestBuilder request : requests) {
            mockMvc.perform(request.header("X-Ops-Token", "wrong").header("X-Operator-Id", OPERATOR))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));
        }
        assertNoRows();
    }
}
