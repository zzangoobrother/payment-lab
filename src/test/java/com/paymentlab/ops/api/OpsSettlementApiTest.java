package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.ops.application.OpsSettlementService;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.SettlementAsyncExecutor;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.AsyncRuns;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.MutableClock;
import com.paymentlab.support.SourceFileFixtures;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestGatewayFaults;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.core.type.TypeReference;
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
    @MockitoSpyBean
    SourceFileParser parser;
    @MockitoSpyBean
    ImportSourceFileJob importSourceFileJob;
    @Autowired
    PaymentService paymentService;
    @Autowired
    CancelService cancelService;
    @Autowired
    SettlementAsyncExecutor asyncExecutor;
    @Autowired
    SettlementProperties properties;

    /** 비동기 실행을 붙잡는 래치. 테스트가 끝나면 모두 풀고 실행기가 빌 때까지 기다린다. */
    private final List<CountDownLatch> releases = new CopyOnWriteArrayList<>();

    @AfterEach
    void finishAsyncRuns() throws InterruptedException {
        releases.forEach(CountDownLatch::countDown);
        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());
    }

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

    /** 주문을 만들고 승인까지 끝낸 결제(결제사 A). */
    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        return paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(amount))), "mock-approve")).view().paymentId();
    }

    /** 결제를 거치지 않고 Mock에 직접 청구한 매입. 대응 청구가 없어 NO_REQUEST가 된다. */
    private void acquireDirectly(String orderRef, long amount) {
        long paymentId = pay(orderRef, amount);
        String extTxId = jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", String.class, paymentId);
        assertThat(mockGateway.submitAcquisition("DIRECT-1", "PURCHASE", extTxId, null, amount, "M001", DAY))
                .isEqualTo(200);
    }

    private void runOk(String jobType, LocalDate businessDate, String provider) throws Exception {
        runJob(jobType, businessDate, provider).andExpect(status().isOk());
    }

    /** 순액 1,000원, 수수료 15원인 지급 예정 행을 그룹마다 하나씩 담은 결제사 A의 파일. */
    private static byte[] payoutFile(LocalDate date, String... groupIds) {
        CsvTamper csv = CsvTamper.of(("HEADER,PAYOUTS,A," + date + ",FINAL\n"
                + "payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
        for (String groupId : groupIds) {
            csv.addRow(List.of(groupId, "M001", date.plusDays(2).toString(), "1000", "15", "KRW", "SCHEDULED"));
        }
        return csv.build();
    }

    private void uploadPayouts(LocalDate date, String... groupIds) throws Exception {
        upload("PAYOUTS", "A", date, "지급 예정", payoutFile(date, groupIds)).andExpect(status().isOk());
    }

    private ResultActions groups(String provider, LocalDate businessDate) throws Exception {
        return query("/payout-groups?provider=" + provider + "&businessDate=" + businessDate);
    }

    /** 템플릿 변수로 넘겨 ID가 인코딩된 질의 문자열을 거쳐 들어오게 한다. */
    private ResultActions group(String provider, String payoutGroupId) throws Exception {
        return mockMvc.perform(authed(get(BASE + "/payout-groups/detail?provider={provider}&payoutGroupId={id}",
                provider, payoutGroupId)));
    }

    private String acquiredGroupId() {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record", String.class);
    }

    private static List<String> names(JsonNode node) {
        return node.propertyNames().stream().toList();
    }

    @Test
    void concurrentImportPayoutsIs409() throws Exception {
        testTime.advance(Duration.ofDays(1));
        byte[] file = payoutFile(DAY, "G-1");
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                for (ResultActions result : List.of(runJob("IMPORT_PAYOUTS", DAY, "A"),
                        upload("PAYOUTS", "A", DAY, "겹친 적재", file))) {
                    result.andExpect(status().isConflict())
                            .andExpect(jsonPath("$.code").value("SETTLEMENT_JOB_RUNNING"));
                }
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        upload("PAYOUTS", "A", DAY, "지급 예정", file).andExpect(status().isOk());

        assertThat(checked).isTrue();
        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    void depositUploadDuringReconcileIs409() throws Exception {
        byte[] deposit = DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build();
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                // 훅은 대사의 쓰기 트랜잭션 안이라, 겹친 요청은 실제 요청처럼 다른 스레드에서 보낸다
                CompletableFuture.supplyAsync(() -> {
                    try {
                        return upload("DEPOSITS", "BANK-001", DAY, "겹친 입금", deposit)
                                .andExpect(status().isConflict())
                                .andExpect(jsonPath("$.code").value("SETTLEMENT_JOB_RUNNING"));
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                }).get(5, TimeUnit.SECONDS);
            }
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());

        runOk("RECONCILE", DAY, null);

        assertThat(checked).isTrue();
        assertThat(runCount()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isZero();
    }

    @Test
    void issuesCanBeFilteredByDepositStage() throws Exception {
        // 파일이 하나도 없는 대사는 승인·매입·입금 단계의 SOURCE_FILE_MISSING을 만든다
        runOk("RECONCILE", DAY.minusDays(1), null);
        long deposits = count("SELECT COUNT(*) FROM reconciliation_issue WHERE stage = 'DEPOSIT'");

        JsonNode page = json(query("/issues?stage=DEPOSIT&size=100"));

        assertThat(deposits).isPositive();
        assertThat(page.get("totalElements").asLong()).isEqualTo(deposits);
        assertThat(texts(page, "stage")).containsOnly("DEPOSIT");
        assertThat(texts(json(query("/issues?stage=AUTHORIZATION&size=100")), "stage"))
                .isNotEmpty().containsOnly("AUTHORIZATION");
    }

    @Test
    void groupDetailShowsBasisAndMembers() throws Exception {
        pay("O-1", 100_000);
        pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-1", canceled));
        testTime.advance(Duration.ofDays(1));
        runOk("SUBMIT_ACQUISITION", DAY, "A");
        runOk("IMPORT_PAYOUTS", DAY, "A");
        runOk("IMPORT_ACQUISITIONS", DAY, "A");
        runOk("RECONCILE", DAY, null);
        String groupId = acquiredGroupId();

        JsonNode detail = json(group("A", groupId));

        assertThat(detail.get("provider").asString()).isEqualTo("A");
        assertThat(detail.get("payoutGroupId").asString()).isEqualTo(groupId);
        JsonNode payout = detail.get("payout");
        assertThat(payout.get("status").asString()).isEqualTo("SCHEDULED");
        assertThat(payout.get("netAmount").asLong()).isEqualTo(206_850);
        assertThat(payout.get("feeAmount").asLong()).isEqualTo(3_150);
        assertThat(payout.get("expectedDate").asString()).isEqualTo(DAY.plusDays(2).toString());
        assertThat(payout.get("merchantId").asString()).isEqualTo("M001");
        assertThat(payout.get("currency").asString()).isEqualTo("KRW");
        assertThat(detail.get("acquisitionDates").valueStream().map(JsonNode::asString))
                .containsExactly(DAY.toString());
        assertThat(detail.get("finalLoaded").asBoolean()).isTrue();
        assertThat(detail.get("ourNet").asLong()).isEqualTo(210_000);
        assertThat(detail.get("policyVersion").asString()).isEqualTo("1");
        assertThat(detail.get("feeRate").decimalValue()).isEqualByComparingTo("0.015");
        assertThat(detail.get("ourFee").asLong()).isEqualTo(3_150);
        assertThat(detail.get("payoutGross").asLong()).isEqualTo(210_000);
        assertThat(detail.get("expectedDeposit").asLong()).isEqualTo(206_850);
        assertThat(detail.get("depositSum").asLong()).isZero();
        assertThat(detail.get("deposits").size()).isZero();

        assertThat(detail.get("issues").size()).isEqualTo(1);
        JsonNode issue = detail.get("issues").get(0);
        assertThat(names(issue)).containsExactlyInAnyOrder("issueType", "status", "expectedAmount",
                "actualAmount", "difference", "lastSeenAt");
        assertThat(issue.get("issueType").asString()).isEqualTo("NOT_DEPOSITED");
        assertThat(issue.get("status").asString()).isEqualTo("WAITING");
        assertThat(issue.get("expectedAmount").asLong()).isEqualTo(206_850);
        assertThat(issue.get("actualAmount").asLong()).isZero();
        assertThat(issue.get("difference").asLong()).isEqualTo(-206_850);
        assertThat(issue.get("lastSeenAt").asString()).isNotBlank();

        List<JsonNode> members = detail.get("members").valueStream().toList();
        assertThat(members).hasSize(2);
        assertThat(members).extracting(member -> member.get("requestAmount").asLong())
                .containsExactlyInAnyOrder(100_000L, 110_000L);
        assertThat(members).allSatisfy(member -> {
            assertThat(names(member)).containsExactlyInAnyOrder("recordId", "externalAcquisitionId", "requestId",
                    "kind", "resultAmount", "entryId", "paymentId", "requestAmount", "counted", "exclusion");
            assertThat(member.get("kind").asString()).isEqualTo("PURCHASE");
            assertThat(member.get("counted").asBoolean()).isTrue();
            assertThat(member.get("exclusion").isNull()).isTrue();
        });
    }

    @Test
    void groupDetailMarksUnrequestedAcquisition() throws Exception {
        acquireDirectly("O-1", 80_000);
        testTime.advance(Duration.ofDays(1));
        runOk("IMPORT_PAYOUTS", DAY, "A");
        runOk("IMPORT_ACQUISITIONS", DAY, "A");

        JsonNode detail = json(group("A", acquiredGroupId()));

        assertThat(detail.get("ourNet").asLong()).isZero();
        assertThat(detail.get("payoutGross").asLong()).isEqualTo(80_000);
        assertThat(detail.get("members").size()).isEqualTo(1);
        JsonNode member = detail.get("members").get(0);
        assertThat(member.get("requestId").asString()).isEqualTo("DIRECT-1");
        assertThat(member.get("resultAmount").asLong()).isEqualTo(80_000);
        assertThat(member.get("counted").asBoolean()).isFalse();
        assertThat(member.get("exclusion").asString()).isEqualTo("NO_REQUEST");
        assertThat(member.get("entryId").isNull()).isTrue();
        assertThat(member.get("paymentId").isNull()).isTrue();
        assertThat(member.get("requestAmount").isNull()).isTrue();
    }

    @Test
    void unknownGroupIs404() throws Exception {
        uploadPayoutsAfterDay("G-1");

        // 같은 ID라도 다른 결제사의 그룹은 없고, 대소문자가 다르면 다른 ID다
        for (ResultActions result : List.of(group("A", "NOPE"), group("B", "G-1"), group("A", "g-1"),
                group("A", "G-1 "), group("A", "가".repeat(64)))) {
            result.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PAYOUT_GROUP_NOT_FOUND"));
        }
    }

    /** DAY가 끝난 뒤 DAY의 지급 예정 파일을 올린다. */
    private void uploadPayoutsAfterDay(String... groupIds) throws Exception {
        testTime.advance(Duration.ofDays(1));
        uploadPayouts(DAY, groupIds);
    }

    @Test
    void groupLookupRejectsBadParametersAndAcceptsOddIds() throws Exception {
        for (String provider : List.of("C", "a", "", "*")) {
            expectInvalid(group(provider, "G-1"));
            expectInvalid(groups(provider, DAY));
        }
        for (String id : List.of("", "x".repeat(65))) {
            expectInvalid(group("A", id));
        }
        for (String path : List.of("/payout-groups", "/payout-groups?provider=A",
                "/payout-groups?businessDate=" + DAY, "/payout-groups?provider=A&businessDate=2026-1-1",
                "/payout-groups?provider=A&businessDate=", "/payout-groups?provider=A&businessDate=2026-13-01",
                "/payout-groups/detail", "/payout-groups/detail?provider=A",
                "/payout-groups/detail?payoutGroupId=G-1")) {
            expectInvalid(query(path));
        }

        String odd = "G/1 %2F%:?&#=+ ";
        uploadPayoutsAfterDay(odd);
        upload("DEPOSITS", "BANK-001", NEXT_DAY, "입금",
                DepositFile.of("BANK-001", NEXT_DAY).row("BT-1", PayoutRef.of("A", odd), 400).build())
                .andExpect(status().isOk());
        runOk("RECONCILE", DAY, null);

        JsonNode detail = json(group("A", odd));

        assertThat(detail.get("payoutGroupId").asString()).isEqualTo(odd);
        assertThat(detail.get("depositSum").asLong()).isEqualTo(400);
        JsonNode deposit = detail.get("deposits").get(0);
        assertThat(names(deposit)).containsExactlyInAnyOrder("bankTransactionId", "actualDate", "amount");
        assertThat(deposit.get("bankTransactionId").asString()).isEqualTo("BT-1");
        assertThat(deposit.get("actualDate").asString()).isEqualTo(NEXT_DAY.toString());
        assertThat(deposit.get("amount").asLong()).isEqualTo(400);
        assertThat(detail.get("issues").valueStream().map(issue -> issue.get("issueType").asString()))
                .contains("DEPOSIT_SHORT");
        // 매입 결과가 없는 그룹
        assertThat(detail.get("members").size()).isZero();
        assertThat(detail.get("finalLoaded").asBoolean()).isFalse();
    }

    @Test
    void groupListUnionsPayoutsAndAcquisitionOnlyGroups() throws Exception {
        acquireDirectly("O-1", 80_000);
        testTime.advance(Duration.ofDays(1));
        runOk("IMPORT_ACQUISITIONS", DAY, "A");
        uploadPayouts(DAY, "0-PAYOUT-ONLY");
        runOk("RECONCILE", DAY, null);
        String acquiredOnly = acquiredGroupId();

        JsonNode items = json(groups("A", DAY)).get("items");

        assertThat(items.size()).isEqualTo(2);
        assertThat(items.valueStream().map(item -> item.get("payoutGroupId").asString()))
                .containsExactlyElementsOf(Stream.of("0-PAYOUT-ONLY", acquiredOnly).sorted().toList());
        Map<String, JsonNode> byId = items.valueStream()
                .collect(Collectors.toMap(item -> item.get("payoutGroupId").asString(), item -> item));
        JsonNode payoutOnly = byId.get("0-PAYOUT-ONLY");
        assertThat(payoutOnly.get("payoutLoaded").asBoolean()).isTrue();
        assertThat(payoutOnly.get("netAmount").asLong()).isEqualTo(1_000);
        assertThat(payoutOnly.get("expectedDate").asString()).isEqualTo(DAY.plusDays(2).toString());
        // PAYOUT_UNVERIFIED와 NOT_DEPOSITED
        assertThat(payoutOnly.get("unresolvedIssues").asLong()).isEqualTo(2);
        JsonNode missing = byId.get(acquiredOnly);
        assertThat(missing.get("payoutLoaded").asBoolean()).isFalse();
        assertThat(missing.get("netAmount").isNull()).isTrue();
        assertThat(missing.get("expectedDate").isNull()).isTrue();
        assertThat(missing.get("unresolvedIssues").asLong()).isEqualTo(1);
        assertThat(json(groups("B", DAY)).get("items").size()).isZero();
        assertThat(json(groups("A", DAY.minusDays(1))).get("items").size()).isZero();

        // 지급 예정이 다른 영업일로 들어와도 매입 결과가 가리키는 그룹에는 지급 예정이 있다
        uploadPayouts(DAY.minusDays(1), acquiredOnly);
        runOk("RECONCILE", DAY, null);

        JsonNode loaded = json(groups("A", DAY)).get("items").valueStream()
                .filter(item -> item.get("payoutGroupId").asString().equals(acquiredOnly))
                .findFirst().orElseThrow();
        assertThat(loaded.get("payoutLoaded").asBoolean()).isTrue();
        assertThat(loaded.get("netAmount").asLong()).isEqualTo(1_000);
        // 해소된 PAYOUT_MISSING은 세지 않는다
        assertThat(loaded.get("unresolvedIssues").asLong()).isEqualTo(count(
                "SELECT COUNT(*) FROM reconciliation_issue WHERE source_ref = 'PAYOUT:A:" + acquiredOnly
                        + "' AND status IN ('WAITING', 'OPEN')"));
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'PAYOUT_MISSING'"
                + " AND status = 'RESOLVED'")).isEqualTo(1);
    }

    @Test
    void groupLookupWritesNothing() throws Exception {
        uploadPayoutsAfterDay("G-1");
        runOk("RECONCILE", DAY, null);
        // 대사 뒤에 들어온 입금. 조회에는 보이지만 이슈는 다음 대사 전까지 그대로다
        upload("DEPOSITS", "BANK-001", NEXT_DAY, "입금",
                DepositFile.of("BANK-001", NEXT_DAY).row("BT-1", "A:G-1", 1_000).build())
                .andExpect(status().isOk());
        List<Map<String, Object>> issues = jdbcTemplate.queryForList("SELECT * FROM reconciliation_issue ORDER BY id");
        List<Map<String, Object>> runs = jdbcTemplate.queryForList("SELECT * FROM settlement_job_run ORDER BY id");
        testTime.advance(Duration.ofDays(5));

        assertThat(json(group("A", "G-1")).get("depositSum").asLong()).isEqualTo(1_000);
        assertThat(json(groups("A", DAY)).get("items").size()).isEqualTo(1);

        assertThat(jdbcTemplate.queryForList("SELECT * FROM reconciliation_issue ORDER BY id")).isEqualTo(issues);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM settlement_job_run ORDER BY id")).isEqualTo(runs);
    }

    @Test
    void jobRunViewShowsFailureCodeDetailAndLeaseExpiry() throws Exception {
        testTime.advance(Duration.ofDays(1));
        doReturn(new SettlementFileResult.Unavailable("HTTP_STATUS")).when(settlementGateway)
                .download(anyString(), anyString(), any(), anyLong());
        runJob("IMPORT_TRANSACTIONS", DAY, "A").andExpect(status().isBadGateway());

        JsonNode failed = json(query("/job-runs")).get("items").get(0);
        assertThat(failed.get("failureCode").asString()).isEqualTo("SETTLEMENT_SOURCE_UNAVAILABLE");
        assertThat(failed.get("failureDetail").asString())
                .isEqualTo("date=2026-12-15 reason=HTTP_STATUS;date=2026-12-16 reason=HTTP_STATUS");
        assertThat(failed.get("leaseExpired").asBoolean()).isFalse();
        JsonNode one = json(query("/job-runs/" + failed.get("id").asLong()));
        assertThat(one).isEqualTo(failed);

        // 프로세스가 죽어 RUNNING으로 남은 실행
        LocalDateTime leaseUntil = utc(testTime.now().plus(Duration.ofMinutes(10)));
        long id = insertRun("RUNNING", "ops", leaseUntil);
        assertThat(json(query("/job-runs/" + id)).get("leaseExpired").asBoolean()).isFalse();
        // lease_until ≤ 지금 경계
        testTime.advance(Duration.ofMinutes(10));

        JsonNode expired = json(query("/job-runs/" + id));
        assertThat(expired.get("status").asString()).isEqualTo("RUNNING");
        assertThat(expired.get("leaseExpired").asBoolean()).isTrue();
        assertThat(expired.get("failureCode").isNull()).isTrue();
        assertThat(expired.get("failureDetail").isNull()).isTrue();
        assertThat(jdbcTemplate.queryForMap("SELECT status, lease_until FROM settlement_job_run WHERE id = ?", id))
                .containsEntry("status", "RUNNING")
                .containsEntry("lease_until", leaseUntil);

        runJob("RECONCILE", DAY, null).andExpect(status().isOk());

        JsonNode abandoned = json(query("/job-runs/" + id));
        assertThat(abandoned.get("status").asString()).isEqualTo("ABANDONED");
        assertThat(abandoned.get("leaseExpired").asBoolean()).isFalse();
        assertThat(abandoned.get("failureCode").isNull()).isTrue();
    }

    @Test
    void haltedSubmitIs502WithRunFailed() throws Exception {
        // halt-after-unresponsive의 기본값이 5라 청구 5건이 필요하다
        for (int i = 1; i <= 5; i++) {
            pay("O-" + i, 1_000);
        }
        testTime.advance(Duration.ofDays(1));
        TestGatewayFaults.neverReaches(settlementGateway, submission -> true);

        runJob("SUBMIT_ACQUISITION", DAY, "A")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_PROVIDER_UNRESPONSIVE"));

        JsonNode failed = json(query("/job-runs")).get("items").get(0);
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failureCode").asString()).isEqualTo("SETTLEMENT_PROVIDER_UNRESPONSIVE");
        assertThat(failed.get("failureDetail").isNull()).isTrue();
    }

    @Test
    void lostRunIs409WithRunId() throws Exception {
        byte[] file = transactionFileOfDay();

        assertRunLost(() -> upload("TRANSACTIONS", "A", DAY, "파일 직접 적재", file));

        // 내려받기 적재가 같은 행을 다시 넣도록 앞의 적재 흔적을 지운다
        jdbcTemplate.update("DELETE FROM provider_transaction_record");
        jdbcTemplate.update("DELETE FROM import_file");
        assertRunLost(() -> runJob("IMPORT_TRANSACTIONS", DAY, "A"));
    }

    /** 적재가 청크 사이에 멈춘 동안 lease를 넘기고 다른 작업을 시작한 뒤 푼다. */
    private void assertRunLost(Callable<ResultActions> loading) throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean();
        doAnswer(invocation -> {
            if (interrupted.compareAndSet(false, true)) {
                testTime.advance(Duration.ofMinutes(11));
                runOk("RECONCILE", DAY, null);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());
        long lastRunId = count("SELECT COALESCE(MAX(id), 0) FROM settlement_job_run");

        ResultActions result = loading.call();

        assertThat(interrupted).isTrue();
        long lostRunId = count("SELECT MIN(id) FROM settlement_job_run WHERE id > " + lastRunId);
        result.andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_RUN_LOST"))
                .andExpect(jsonPath("$.runId").value(lostRunId));
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run WHERE id = ?",
                String.class, lostRunId)).isEqualTo("ABANDONED");
    }

    @Test
    void lostRevalidationRunDoesNotPurgeTheStuckFile() throws Exception {
        byte[] content = depositsOfDay("BT-1", "BT-2");
        long id = stuckDeposits(content);
        Map<String, Object> fileBefore = SourceFileFixtures.row(jdbcTemplate, id);
        long recordsBefore = SourceFileFixtures.recordCount(jdbcTemplate, id);
        assertThat(recordsBefore).isPositive();
        AtomicBoolean lost = new AtomicBoolean();
        doAnswer(invocation -> {
            loseOwnership(lost);
            throw new SourceFileRejectedException(RejectReason.MALFORMED_ROW);
        }).when(parser).parse(any(), any(), any(), any());

        assertLostRevalidation(id, lost);

        assertThat(SourceFileFixtures.row(jdbcTemplate, id)).isEqualTo(fileBefore);
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, id)).isEqualTo(recordsBefore);
    }

    @Test
    void lostRevalidationRunDoesNotReopenTheRejectedFile() throws Exception {
        long id = rejectedDeposits(depositsOfDay("BT-1"));
        Map<String, Object> fileBefore = SourceFileFixtures.row(jdbcTemplate, id);
        AtomicBoolean lost = new AtomicBoolean();
        doAnswer(invocation -> {
            loseOwnership(lost);
            return invocation.callRealMethod();
        }).when(parser).parse(any(), any(), any(), any());

        assertLostRevalidation(id, lost);

        assertThat(SourceFileFixtures.row(jdbcTemplate, id)).isEqualTo(fileBefore);
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, id)).isZero();
    }

    /** lease를 넘기고 다른 작업을 시작해 돌던 실행을 ABANDONED로 만든다. */
    private void loseOwnership(AtomicBoolean lost) throws Exception {
        if (lost.compareAndSet(false, true)) {
            testTime.advance(Duration.ofMinutes(11));
            runOk("RECONCILE", DAY, null);
        }
    }

    private void assertLostRevalidation(long importFileId, AtomicBoolean lost) throws Exception {
        long lastRunId = count("SELECT COALESCE(MAX(id), 0) FROM settlement_job_run");

        ResultActions result = revalidate(importFileId, "재검증");

        assertThat(lost).isTrue();
        long lostRunId = count("SELECT MIN(id) FROM settlement_job_run WHERE id > " + lastRunId);
        result.andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_RUN_LOST"))
                .andExpect(jsonPath("$.runId").value(lostRunId));
        assertThat(revalidationAudits()).isEmpty();
    }

    @Test
    void rejectionBodyTellsWhichFileAndPhaseWasRejected() throws Exception {
        byte[] stuck = depositsOfDay("BT-1");
        long stuckId = stuckDeposits(stuck);
        SourceFileFixtures.rejectContent(parser, stuck, RejectReason.MALFORMED_ROW);

        upload("DEPOSITS", "BANK-001", DAY, "고친 파일", depositsOfDay("BT-2")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"))
                .andExpect(jsonPath("$.reason").value("MALFORMED_ROW"))
                .andExpect(jsonPath("$.phase").value("PRECOMPLETION"))
                .andExpect(jsonPath("$.importFileId").value(stuckId));

        revalidate(stuckId, "재검증").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.phase").value("REVALIDATION"))
                .andExpect(jsonPath("$.importFileId").value(stuckId));

        byte[] own = depositsOfDay("BT-3");
        SourceFileFixtures.rejectContent(parser, own, RejectReason.MALFORMED_ROW);
        ResultActions rejected = upload("DEPOSITS", "BANK-001", DAY, "깨진 파일", own)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.phase").value("LOAD"));
        rejected.andExpect(jsonPath("$.importFileId").value(count("SELECT MAX(id) FROM import_file")));
    }

    @Test
    void sourceFilesAreListedByFilterWithoutContent() throws Exception {
        byte[] file = transactionFileOfDay();
        upload("TRANSACTIONS", "A", DAY, "직접 적재", file).andExpect(status().isOk());
        upload("TRANSACTIONS", "A", DAY, "깨진 파일", new byte[] {'x'}).andExpect(status().isBadRequest());
        // 내려받기는 DAY와 전 영업일의 파일 두 개를 받는다
        runJob("IMPORT_PAYOUTS", DAY, "B").andExpect(status().isOk());

        JsonNode all = json(query("/source-files"));
        assertThat(all.get("totalElements").asLong()).isEqualTo(4);
        assertThat(all.get("page").asInt()).isZero();
        assertThat(all.get("size").asInt()).isEqualTo(20);
        List<Long> ids = all.get("items").valueStream().map(item -> item.get("id").asLong()).toList();
        assertThat(ids).isSortedAccordingTo(Comparator.reverseOrder());
        for (JsonNode item : all.get("items")) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "type", "source", "businessDate",
                    "status", "rejectReason", "completeness", "rowCount", "insertedCount", "duplicateCount",
                    "conflictCount", "importedBy", "createdAt", "completedAt", "reconciledAt", "downloadedAt");
            assertThat(item.get("downloadedAt").isNull()).isEqualTo(!item.get("source").asString().equals("B"));
        }

        JsonNode rejected = json(query("/source-files?status=REJECTED"));
        assertThat(rejected.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = rejected.get("items").get(0);
        assertThat(row.get("rejectReason").asString()).isEqualTo("HEADER_MISMATCH");
        assertThat(row.get("completeness").isNull()).isTrue();
        assertThat(row.get("type").asString()).isEqualTo("TRANSACTIONS");
        assertThat(row.get("source").asString()).isEqualTo("A");
        assertThat(row.get("businessDate").asString()).isEqualTo(DAY.toString());
        assertThat(row.get("importedBy").asString()).isEqualTo(OPERATOR);
        assertThat(row.get("createdAt").asString()).isNotEmpty();

        assertThat(json(query("/source-files?type=PAYOUTS")).get("totalElements").asLong()).isEqualTo(2);
        assertThat(texts(json(query("/source-files?source=A")), "type")).containsExactly("TRANSACTIONS",
                "TRANSACTIONS");
        assertThat(texts(json(query("/source-files?businessDate=" + DAY.minusDays(1))), "type"))
                .containsExactly("PAYOUTS");
        assertThat(texts(json(query("/source-files?type=TRANSACTIONS&source=A&businessDate=" + DAY
                + "&status=LOADED")), "status")).containsExactly("LOADED");
        assertThat(json(query("/source-files?source=Z")).get("totalElements").asLong()).isZero();

        JsonNode second = json(query("/source-files?page=1&size=3"));
        assertThat(second.get("totalElements").asLong()).isEqualTo(4);
        assertThat(second.get("items").size()).isEqualTo(1);
        assertThat(second.get("items").get(0).get("id").asLong()).isEqualTo(ids.getLast());
    }

    @Test
    void sourceFileQueriesRejectMalformedParameters() throws Exception {
        for (String parameters : List.of("type=X", "status=X", "businessDate=2026-13-01", "size=0", "size=101",
                "page=-1", "source=", "type=", "status=", "businessDate=")) {
            expectInvalid(query("/source-files?" + parameters));
        }
    }

    @Test
    void jobRunLookupOfUnknownIdIs404() throws Exception {
        for (String id : List.of("0", "-1", "999999")) {
            query("/job-runs/" + id)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SETTLEMENT_JOB_RUN_NOT_FOUND"));
        }
        expectInvalid(query("/job-runs/abc"));
    }

    @Test
    void jobRunFilterAcceptsSchedulerTriggerAndRejectsMalformed() throws Exception {
        long scheduled = insertRun("SUCCEEDED", "system:scheduler", utc(testTime.now()));
        insertRun("SUCCEEDED", "ops", utc(testTime.now()));

        JsonNode page = json(query("/job-runs?triggeredBy=system:scheduler"));

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        assertThat(page.get("items").get(0).get("id").asLong()).isEqualTo(scheduled);
        assertThat(json(query("/job-runs?triggeredBy=" + "a".repeat(64))).get("totalElements").asLong()).isZero();
        expectInvalid(query("/job-runs?triggeredBy="));
        expectInvalid(query("/job-runs?triggeredBy=" + "a".repeat(65)));
    }

    @Test
    void operatorCannotImpersonateScheduler() throws Exception {
        mockMvc.perform(post(BASE + "/jobs").header("X-Ops-Token", OPS_TOKEN)
                        .header("X-Operator-Id", "system:scheduler")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(jobBody("RECONCILE", DAY, null, "사유"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));

        assertThat(runCount()).isZero();
    }

    private static byte[] depositsOfDay(String... bankTransactionIds) {
        DepositFile file = DepositFile.of("BANK-001", DAY);
        for (String id : bankTransactionIds) {
            file.row(id, "A:G-1", 100);
        }
        return file.build();
    }

    private void uploadDeposits(byte[] content) {
        importSourceFileJob.upload(SourceType.DEPOSITS, "BANK-001", DAY, content, "ops", "테스트");
    }

    private long rejectedDeposits(byte[] content) {
        SourceFileFixtures.rejectContent(parser, content, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> uploadDeposits(content)).isInstanceOf(SourceFileRejectedException.class);
        SourceFileFixtures.acceptAgain(parser);
        return count("SELECT MAX(id) FROM import_file");
    }

    private long stuckDeposits(byte[] content) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> uploadDeposits(content)).hasMessage("중단");
        reset(hooks);
        return count("SELECT MAX(id) FROM import_file");
    }

    private ResultActions revalidate(Object importFileId, String reason) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("reason", reason);
        return mockMvc.perform(authed(post(BASE + "/source-files/" + importFileId + "/revalidate"))
                .contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body)));
    }

    /** "대상ID:전 상태>후 상태" 목록. 재검증의 감사 로그만 본다. */
    private List<String> revalidationAudits() {
        return jdbcTemplate.query("SELECT target_id, before_state, after_state, operator_id FROM ops_audit_log"
                        + " WHERE action = 'REVALIDATE_SOURCE_FILE' AND target_type = 'IMPORT_FILE' ORDER BY id",
                (rs, n) -> {
                    assertThat(rs.getString("operator_id")).isEqualTo(OPERATOR);
                    return rs.getLong("target_id") + ":" + rs.getString("before_state") + ">"
                            + rs.getString("after_state");
                });
    }

    @Test
    void revalidateEndpointReturnsSummaryAndAuditsTheChange() throws Exception {
        long id = rejectedDeposits(depositsOfDay("BT-1"));

        JsonNode summary = json(revalidate(id, "설정을 고쳤다"));

        assertThat(summary.get("jobType").asString()).isEqualTo("IMPORT_DEPOSITS");
        assertThat(summary.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(summary.get("counts").get("importFileId").asLong()).isEqualTo(id);
        assertThat(revalidationAudits()).containsExactly(id + ":REJECTED>LOADED");
        assertThat(jdbcTemplate.queryForMap("SELECT triggered_by, reason FROM settlement_job_run"
                + " ORDER BY id DESC LIMIT 1"))
                .containsEntry("triggered_by", OPERATOR)
                .containsEntry("reason", "설정을 고쳤다");
    }

    @Test
    void revalidateRejectionIs400AndIsAuditedWithTheStatesThisRunSaw() throws Exception {
        byte[] x = depositsOfDay("BT-1", "BT-2");
        long targetId = rejectedDeposits(depositsOfDay("BT-3"));
        byte[] target = SourceFileFixtures.content(jdbcTemplate, targetId);
        long stuckId = stuckDeposits(x);
        SourceFileFixtures.rejectContent(parser, x, RejectReason.MALFORMED_ROW);

        // 선완료 거부는 대상을 건드리지 않았다
        revalidate(targetId, "재검증").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"));
        assertThat(revalidationAudits()).isEmpty();

        revalidate(stuckId, "재검증").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_REJECTED"))
                .andExpect(jsonPath("$.reason").value("MALFORMED_ROW"));
        assertThat(revalidationAudits()).containsExactly(stuckId + ":LOADING>REJECTED");

        SourceFileFixtures.rejectContent(parser, target, RejectReason.MALFORMED_ROW);
        revalidate(targetId, "재검증").andExpect(status().isBadRequest());
        assertThat(revalidationAudits()).containsExactly(stuckId + ":LOADING>REJECTED",
                targetId + ":REJECTED>REJECTED");

        // 404와 409는 남기지 않는다
        revalidate(targetId + 999, "재검증").andExpect(status().isNotFound());
        SourceFileFixtures.acceptAgain(parser);
        uploadDeposits(depositsOfDay("BT-9"));
        revalidate(count("SELECT MAX(id) FROM import_file"), "재검증").andExpect(status().isConflict());
        assertThat(revalidationAudits()).hasSize(2);
    }

    @Test
    void auditStatesComeFromTheRunNotFromALaterRead() throws Exception {
        byte[] content = depositsOfDay("BT-1");
        long id = stuckDeposits(content);
        SourceFileFixtures.rejectContent(parser, content, RejectReason.MALFORMED_ROW);
        revalidate(id, "첫 재검증").andExpect(status().isBadRequest());
        SourceFileFixtures.acceptAgain(parser);
        // 실행이 끝난 뒤 ops가 감사 로그를 쓰기 전에 다른 실행이 상태를 바꾼 것을 흉내 낸다
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE import_file SET status = 'REJECTED', completeness = NULL WHERE id = ?", id);
            return result;
        }).when(importSourceFileJob).revalidate(anyLong(), anyString(), anyString());

        revalidate(id, "둘째 재검증").andExpect(status().isOk());

        assertThat(revalidationAudits()).containsExactly(id + ":LOADING>REJECTED", id + ":REJECTED>LOADED");
    }

    @Test
    void revalidateErrorCodes() throws Exception {
        uploadDeposits(depositsOfDay("BT-1"));
        long loaded = count("SELECT MAX(id) FROM import_file");
        long runs = runCount();

        revalidate(loaded, "재검증").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_ALREADY_LOADED"));
        revalidate(loaded + 999, "재검증").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SOURCE_FILE_NOT_FOUND"));
        expectInvalid(revalidate(loaded, null));
        expectInvalid(revalidate(loaded, "  "));
        expectInvalid(revalidate(loaded, "가".repeat(201)));
        // 200자는 형식 오류가 아니다
        revalidate(loaded, "가".repeat(200)).andExpect(status().isConflict());

        assertThat(runCount()).isEqualTo(runs);
        assertThat(revalidationAudits()).isEmpty();
    }

    @Test
    void revalidateWithBadIdsIsClientError() throws Exception {
        for (String id : List.of("0", "-1")) {
            revalidate(id, "재검증").andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SOURCE_FILE_NOT_FOUND"));
        }
        expectInvalid(revalidate("abc", "재검증"));
        expectInvalid(revalidate("9223372036854775808", "재검증"));

        assertThat(runCount()).isZero();
        assertThat(revalidationAudits()).isEmpty();
    }

    private long insertRun(String status, String triggeredBy, LocalDateTime leaseUntil) {
        jdbcTemplate.update("INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until,"
                + " triggered_by, reason, started_at) VALUES ('IMPORT_TRANSACTIONS', ?, 'A', ?, ?, ?, '테스트', ?)",
                DAY, status, leaseUntil, triggeredBy, utc(testTime.now()));
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM settlement_job_run", Long.class);
    }

    private ResultActions runAsync(String jobType, LocalDate businessDate, String provider) throws Exception {
        Map<String, Object> body = jobBody(jobType, businessDate, provider, "비동기 실행");
        body.put("async", true);
        return postJob(body);
    }

    /** 202 응답의 모양과 Location을 확인하고 실행 ID를 돌려준다. */
    private long accepted(ResultActions result) throws Exception {
        String content = result.andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.counts").isEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long runId = jsonMapper.readTree(content).get("runId").asLong();
        result.andExpect(header().string("Location", BASE + "/job-runs/" + runId));
        return runId;
    }

    /** 실행이 그 상태가 될 때까지 조회 API를 다시 읽는다(상한 5초). */
    private JsonNode awaitRun(long runId, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            JsonNode run = json(query("/job-runs/" + runId));
            if (expected.equals(run.get("status").asString())) {
                return run;
            }
            assertThat(System.nanoTime()).as("실행 %s의 상태 %s 대기: %s", runId, expected, run).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private CountDownLatch newRelease() {
        CountDownLatch release = new CountDownLatch(1);
        releases.add(release);
        return release;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("재개 신호 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Long> counts(JsonNode node) {
        return jsonMapper.convertValue(node, new TypeReference<Map<String, Long>>() { });
    }

    @Test
    void asyncReconcileIs202ThenSucceeds() throws Exception {
        byte[] file = transactionFileOfDay();
        upload("TRANSACTIONS", "A", DAY, "원본", file).andExpect(status().isOk());
        Map<String, Long> synchronous = counts(json(runJob("RECONCILE", DAY, null)).get("counts"));
        assertThat(synchronous).containsEntry("authKeys", 1L).containsEntry("files", 1L);
        // 같은 준비를 다시 만든다
        for (String table : List.of("reconciliation_issue", "provider_transaction_record", "import_file",
                "settlement_job_run")) {
            jdbcTemplate.execute("DELETE FROM " + table);
        }
        feePolicies.restoreSeed();
        upload("TRANSACTIONS", "A", DAY, "원본", file).andExpect(status().isOk());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = newRelease();
        doAnswer(invocation -> {
            entered.countDown();
            await(release);
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());

        long runId = accepted(runAsync("RECONCILE", DAY, null));

        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(json(query("/job-runs/" + runId)).get("status").asString()).isEqualTo("RUNNING");
        release.countDown();
        assertThat(counts(awaitRun(runId, "SUCCEEDED").get("summary"))).isEqualTo(synchronous);
    }

    @Test
    void asyncStartConflictsAnswerImmediately() throws Exception {
        testTime.advance(Duration.ofDays(1));
        long running = insertRun("RUNNING", "ops", utc(testTime.now().plus(Duration.ofMinutes(10))));

        // 여유보다 많이 거부돼도 여유가 새지 않는다
        for (int i = 0; i <= properties.job().asyncThreads(); i++) {
            runAsync("RECONCILE", DAY, null)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SETTLEMENT_JOB_RUNNING"));
        }
        assertThat(runCount()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM settlement_job_run WHERE id = ?", running);
        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, item_count, prepared_by,"
                + " prepare_reason, prepared_at) VALUES (?, 1, 'PREPARED', 0, 'ops', '테스트', ?)", DAY,
                utc(testTime.now()));
        for (int i = 0; i <= properties.job().asyncThreads(); i++) {
            runAsync("IMPORT_TRANSACTIONS", DAY, "A")
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("SETTLEMENT_CLOSE_IN_PROGRESS"))
                    .andExpect(jsonPath("$.businessDate").value(DAY.toString()));
        }
        assertThat(runCount()).isZero();
    }

    @Test
    void asyncImportFailureIsVisibleOnTheRun() throws Exception {
        testTime.advance(Duration.ofDays(1));
        doReturn(new SettlementFileResult.Unavailable("HTTP_STATUS")).when(settlementGateway)
                .download(anyString(), anyString(), any(), anyLong());

        long runId = accepted(runAsync("IMPORT_TRANSACTIONS", DAY, "A"));

        assertThat(awaitRun(runId, "FAILED").get("failureCode").asString())
                .isEqualTo("SETTLEMENT_SOURCE_UNAVAILABLE");
    }

    @Test
    void asyncCloseNotReadyIsAFailedRun() throws Exception {
        testTime.advance(Duration.ofDays(1));

        long runId = accepted(runAsync("CLOSE_SETTLEMENT", DAY, null));

        assertThat(awaitRun(runId, "FAILED").get("failureCode").asString())
                .isEqualTo("SETTLEMENT_CLOSE_NOT_READY");
        assertThat(count("SELECT COUNT(*) FROM settlement_run")).isZero();
    }

    @Test
    void asyncBusyIs503() throws Exception {
        authorize("R-1");
        assertThat(mockGatewayB.authorizeStatus("R-2", 10_000, "mock-approve", testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofDays(1));
        List<CountDownLatch> held = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            CountDownLatch release = newRelease();
            held.add(release);
            await(release);
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        long first = accepted(runAsync("IMPORT_TRANSACTIONS", DAY, "A"));
        awaitSize(held, 1);
        long second = accepted(runAsync("IMPORT_TRANSACTIONS", DAY, "B"));
        awaitSize(held, 2);
        long before = runCount();

        runAsync("IMPORT_ACQUISITIONS", DAY, "A")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_ASYNC_BUSY"));
        assertThat(runCount()).isEqualTo(before);

        held.get(0).countDown();
        awaitRun(first, "SUCCEEDED");
        // 실행이 끝난 직후에는 아직 여유를 놓기 전일 수 있어 503이 아닐 때까지 다시 낸다
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        ResultActions result = runAsync("IMPORT_ACQUISITIONS", DAY, "A");
        while (result.andReturn().getResponse().getStatus() == 503 && System.nanoTime() < deadline) {
            Thread.sleep(20);
            result = runAsync("IMPORT_ACQUISITIONS", DAY, "A");
        }
        long third = accepted(result);
        assertThat(runCount()).isEqualTo(before + 1);
        // 셋째(청구한 적이 없어 매입 파일이 비어 있다)는 청크가 없어 훅에 걸리지 않는다
        held.get(1).countDown();
        awaitRun(second, "SUCCEEDED");
        awaitRun(third, "SUCCEEDED");
    }

    private static void awaitSize(List<?> list, int size) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (list.size() < size) {
            assertThat(System.nanoTime()).as("훅 진입 %s건 대기", size).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    @Test
    void syncIsUnchangedWhenAsyncIsAbsentOrFalse() throws Exception {
        testTime.advance(Duration.ofDays(1));
        Map<String, Object> absent = jobBody("IMPORT_TRANSACTIONS", DAY, "A", "동기");
        Map<String, Object> no = jobBody("IMPORT_TRANSACTIONS", DAY, "A", "동기");
        no.put("async", false);

        for (Map<String, Object> body : List.of(absent, no)) {
            postJob(body)
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.counts.files").value(2));
        }
    }

    @Test
    void asyncRunThatLostItsLeaseCannotWrite() throws Exception {
        // 두 영업일의 파일에 한 건씩 담아, 첫 파일의 청크 뒤에도 적재할 행이 남게 한다
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        authorize("R-2");
        testTime.advance(Duration.ofDays(1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = newRelease();
        AtomicBoolean paused = new AtomicBoolean();
        doAnswer(invocation -> {
            if (paused.compareAndSet(false, true)) {
                entered.countDown();
                await(release);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());
        long runId = accepted(runAsync("IMPORT_TRANSACTIONS", NEXT_DAY, "A"));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        testTime.advance(Duration.ofMinutes(11));
        runOk("RECONCILE", DAY, null);
        assertThat(json(query("/job-runs/" + runId)).get("status").asString()).isEqualTo("ABANDONED");
        long records = count("SELECT COUNT(*) FROM provider_transaction_record");
        long files = count("SELECT COUNT(*) FROM import_file");
        release.countDown();
        AsyncRuns.awaitIdle(asyncExecutor, properties.job().asyncThreads());

        assertThat(records).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM provider_transaction_record")).isEqualTo(records);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(files);
        assertThat(json(query("/job-runs/" + runId)).get("status").asString()).isEqualTo("ABANDONED");
    }

    @Test
    void asyncFlagMustBeBooleanOrAbsent() throws Exception {
        for (Object value : List.of("true", "false", "yes", "", 1, 0, 1.5, Map.of(), List.of(), List.of(true))) {
            Map<String, Object> body = jobBody("RECONCILE", DAY, null, "사유");
            body.put("async", value);
            expectInvalid(postJob(body));
        }
        assertThat(runCount()).isZero();

        // null은 생략과 같이 동기다
        Map<String, Object> body = jobBody("RECONCILE", DAY, null, "사유");
        body.put("async", null);
        postJob(body).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    @Test
    void settlementApiRequiresOpsToken() throws Exception {
        List<MockHttpServletRequestBuilder> requests = List.of(
                post(BASE + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(jobBody("RECONCILE", DAY, null, "사유"))),
                post(BASE + "/source-files?type=TRANSACTIONS&source=A&businessDate=2026-12-15&reason=x")
                        .contentType("text/csv").content("x"),
                get(BASE + "/job-runs"),
                get(BASE + "/job-runs/1"),
                post(BASE + "/source-files/1/revalidate").contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "사유"))),
                get(BASE + "/source-files"),
                get(BASE + "/schedule/days"),
                get(BASE + "/schedule/days/2026-12-15"),
                get(BASE + "/issues"),
                get(BASE + "/issues/1"),
                get(BASE + "/payout-groups?provider=A&businessDate=2026-12-15"),
                get(BASE + "/payout-groups/detail?provider=A&payoutGroupId=G-1"));
        for (MockHttpServletRequestBuilder request : requests) {
            mockMvc.perform(request.header("X-Ops-Token", "wrong").header("X-Operator-Id", OPERATOR))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("OPS_UNAUTHORIZED"));
        }
        assertNoRows();
    }
}
