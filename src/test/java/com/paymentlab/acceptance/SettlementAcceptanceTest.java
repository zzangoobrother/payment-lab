package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.assertj.core.groups.Tuple;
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
 * 정산 인수 테스트(T09·T10·T11과 PDF 예시, Phase 4a·4b·4c 설계 6장). 정산 작업·파일 업로드·마감 명령은 운영
 * API로만 실행하고 결과는 DB 행과 조회 API로 확인한다. 영업일마다의 순서는 4b 설계 5.1(청구 → 거래 내역 →
 * 지급 예정 → 매입 결과 → 대사)이고 마감은 그 뒤의 ⑥이다.
 */
@AutoConfigureMockMvc
// 중단 시나리오가 대상 하나마다 커밋되는 모습을 보려고 1로 둔다. 청크 크기는 결과를 바꾸지 않는다
@TestPropertySource(properties = "settlement.close.chunk-size=1")
class SettlementAcceptanceTest extends PartialCancelScenarios {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-acceptance";
    private static final String REASON = "인수 테스트";
    /** 설정된 결제사 전부. B는 거래가 없어도 빈 파일을 적재해야 파일 미도착이 남지 않는다. */
    private static final List<String> PROVIDERS = List.of("A", "B");
    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    /** S-2의 지급 예정일(매입 영업일 + 2일). */
    private static final LocalDate EXPECTED_DATE = DAY.plusDays(2);
    private static final String BANK_ACCOUNT_REF = "BANK-001";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    CancelService cancelService;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SettlementHooks hooks;

    /** 영업일 D의 PDF p.13 예시 결제 3건. canceled(30,000원)는 D에 취소했다. */
    private record PdfExample(long first, long second, long canceled) {
    }

    private PdfExample pdfExample() {
        long first = pay("O-1", 100_000);
        long second = pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancel(canceled);
        return new PdfExample(first, second, canceled);
    }

    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, amount, "mock-approve"))
                .view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + paymentId, paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    private ResultActions postJob(String jobType, LocalDate businessDate, String provider) throws Exception {
        String body = "{\"jobType\":\"" + jobType + "\",\"businessDate\":\"" + businessDate + "\""
                + (provider == null ? "" : ",\"provider\":\"" + provider + "\"")
                + ",\"reason\":\"" + REASON + "\"}";
        return mockMvc.perform(post(BASE + "/jobs")
                .header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void runJob(String jobType, LocalDate businessDate, String provider) throws Exception {
        postJob(jobType, businessDate, provider)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    private void upload(String type, String source, LocalDate businessDate, byte[] content) throws Exception {
        mockMvc.perform(post(BASE + "/source-files")
                        .header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR)
                        .queryParam("type", type).queryParam("source", source)
                        .queryParam("businessDate", businessDate.toString()).queryParam("reason", REASON)
                        .contentType("text/csv").content(content))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    /** ① 청구. */
    private void submit(LocalDate businessDate) throws Exception {
        for (String provider : PROVIDERS) {
            runJob("SUBMIT_ACQUISITION", businessDate, provider);
        }
    }

    /** ② 거래 내역, ③ 지급 예정, ④ 매입 결과. */
    private void importFiles(LocalDate businessDate) throws Exception {
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", businessDate, provider);
            runJob("IMPORT_PAYOUTS", businessDate, provider);
            runJob("IMPORT_ACQUISITIONS", businessDate, provider);
        }
    }

    /** ⑤ 대사. */
    private void reconcile(LocalDate businessDate) throws Exception {
        runJob("RECONCILE", businessDate, null);
    }

    /** 영업일이 끝난 뒤의 하루 흐름 ①~⑤. */
    private void daily(LocalDate businessDate) throws Exception {
        submit(businessDate);
        importFiles(businessDate);
        reconcile(businessDate);
    }

    /** 입금 단계를 뺀 미해결 이슈. 승인·매입·내부 단계의 기대는 4a 그대로다. */
    private List<JsonNode> unresolved() throws Exception {
        return unresolvedOfAllStages().stream().filter(item -> !isDeposit(item)).toList();
    }

    private static boolean isDeposit(JsonNode item) {
        return "DEPOSIT".equals(item.get("stage").asString());
    }

    /** 이슈 조회 API에서 아직 풀리지 않은(WAITING·OPEN) 이슈. */
    private List<JsonNode> unresolvedOfAllStages() throws Exception {
        List<JsonNode> items = new ArrayList<>();
        for (String issueStatus : List.of("WAITING", "OPEN")) {
            String body = mockMvc.perform(get(BASE + "/issues")
                            .header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR)
                            .queryParam("status", issueStatus).queryParam("size", "100"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            jsonMapper.readTree(body).get("items").valueStream().forEach(items::add);
        }
        return items;
    }

    private void assertUnresolved(Tuple... expected) throws Exception {
        assertThat(unresolved())
                .extracting(item -> item.get("issueType").asString(), item -> item.get("status").asString())
                .containsExactlyInAnyOrder(expected);
    }

    private void assertUnresolvedDeposit(Tuple... expected) throws Exception {
        assertThat(unresolvedOfAllStages().stream().filter(SettlementAcceptanceTest::isDeposit))
                .extracting(item -> item.get("issueType").asString(), item -> item.get("status").asString())
                .containsExactlyInAnyOrder(expected);
    }

    private void assertNoUnresolvedIssues() throws Exception {
        assertThat(unresolved()).isEmpty();
    }

    private Map<String, Object> issueRow(String issueType) {
        return jdbcTemplate.queryForMap("SELECT * FROM reconciliation_issue WHERE issue_type = ?", issueType);
    }

    private long entryId(long paymentId, String action) {
        return count("SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.payment_id = ? AND l.method = 'CARD' AND e.action = ?", paymentId, action);
    }

    private String requestStatus(long paymentId, String action) {
        return jdbcTemplate.queryForObject("SELECT status FROM acquisition_request WHERE payment_entry_id = ?",
                String.class, entryId(paymentId, action));
    }

    private long acquiredSum(String kind) {
        return count("SELECT COALESCE(SUM(amount), 0) FROM acquisition_record WHERE status = 'ACQUIRED'"
                + " AND kind = ?", kind);
    }

    private LedgerSnapshot snapshot() {
        return LedgerSnapshot.take(jdbcTemplate);
    }

    /** 설계 6장 공통 검사: 정산이 결제·포인트 행을 바꾸지 않았고 포인트 불변식이 유지된다. */
    private void assertLedgersIntact(LedgerSnapshot before) {
        snapshot().assertUnchangedSince(before);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void s1_pdfExampleNetAcquisitionIs210000() throws Exception {
        PdfExample example = pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(DAY);

        assertThat(requestStatus(example.first(), "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(requestStatus(example.second(), "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(requestStatus(example.canceled(), "AUTHORIZE")).isEqualTo("NETTED");
        assertThat(requestStatus(example.canceled(), "CANCEL")).isEqualTo("NETTED");
        assertThat(count("SELECT COUNT(*) FROM acquisition_request")).isEqualTo(4);
        assertThat(count("SELECT COUNT(*) FROM acquisition_record WHERE status = 'ACQUIRED'")).isEqualTo(2);
        assertThat(acquiredSum("PURCHASE") - acquiredSum("REFUND")).isEqualTo(210_000);
        // 앞부분의 수치: 승인 합계 240,000원, 매입 전 취소 30,000원
        assertThat(count("SELECT SUM(amount) FROM provider_transaction_record WHERE kind = 'AUTH'"))
                .isEqualTo(240_000);
        assertThat(count("SELECT SUM(amount) FROM provider_transaction_record WHERE kind = 'CANCEL'"))
                .isEqualTo(30_000);
        assertNoUnresolvedIssues();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void t09c_droppedAcquisitionWaitsThenOpens() throws Exception {
        PdfExample example = pdfExample();
        long entryId = entryId(example.second(), "AUTHORIZE");
        mockGateway.armAcquisitionFault("ACQ-" + entryId, "DROP", 0);
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(DAY);

        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        Map<String, Object> waiting = issueRow("NOT_ACQUIRED");
        assertThat(waiting.get("source_ref")).isEqualTo("ENTRY:" + entryId);

        nextDay();
        daily(NEXT_DAY);

        assertUnresolved(tuple("NOT_ACQUIRED", "OPEN"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        Map<String, Object> open = issueRow("NOT_ACQUIRED");
        assertThat(open.get("id")).isEqualTo(waiting.get("id"));
        assertThat(open.get("first_seen_at")).isEqualTo(waiting.get("first_seen_at"));
        assertLedgersIntact(before);
    }

    @Test
    void t09d_duplicateAcquisitionRowIsReported() throws Exception {
        PdfExample example = pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        submit(DAY);
        importFiles(DAY);
        byte[] file = mockGateway.settlementFile("acquisitions", DAY);
        String requestId = "ACQ-" + entryId(example.first(), "AUTHORIZE");
        List<String> duplicate = new ArrayList<>(new String(file, StandardCharsets.UTF_8).lines()
                .map(line -> List.of(line.split(",", -1)))
                .filter(fields -> fields.size() > 1 && fields.get(1).equals(requestId))
                .findFirst().orElseThrow());
        duplicate.set(0, "A-ACQ-DUPLICATE");

        upload("ACQUISITIONS", "A", DAY, CsvTamper.of(file).addRow(duplicate).build());
        reconcile(DAY);

        assertUnresolved(tuple("DUPLICATE_ACQUISITION", "OPEN"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void t09e_omittedTransactionRowIsExternalMissing() throws Exception {
        PdfExample example = pdfExample();
        String omitted = requestId(example.first(), "AUTHORIZE");
        LedgerSnapshot before = snapshot();
        nextDay();
        submit(DAY);
        // A의 거래 내역은 내려받지 않고, 승인 한 행을 뺀 파일을 올린다
        upload("TRANSACTIONS", "A", DAY, CsvTamper.of(mockGateway.settlementFile("transactions", DAY))
                .removeRow(row -> row.get(2).equals(omitted)).build());
        runJob("IMPORT_TRANSACTIONS", DAY, "B");
        for (String provider : PROVIDERS) {
            runJob("IMPORT_PAYOUTS", DAY, provider);
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }

        reconcile(DAY);

        assertUnresolved(tuple("EXTERNAL_MISSING", "OPEN"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(issueRow("EXTERNAL_MISSING").get("source_ref")).isEqualTo("AUTH:A:" + omitted);
        assertLedgersIntact(before);
    }

    @Test
    void q1_cancelNextDayBecomesRefundOfNextDay() throws Exception {
        long paymentId = pay("O-1", 100_000);
        LedgerSnapshot beforeCancel = snapshot();
        nextDay();
        daily(DAY);
        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertNoUnresolvedIssues();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(beforeCancel);

        cancel(paymentId);
        LedgerSnapshot before = snapshot();
        nextDay();
        daily(NEXT_DAY);

        assertThat(jdbcTemplate.queryForList(
                "SELECT kind, status, business_date FROM acquisition_request ORDER BY id"))
                .extracting(row -> row.get("kind"), row -> row.get("status"),
                        row -> row.get("business_date").toString())
                .containsExactly(tuple("PURCHASE", "ACCEPTED", DAY.toString()),
                        tuple("REFUND", "ACCEPTED", NEXT_DAY.toString()));
        assertThat(jdbcTemplate.queryForList(
                "SELECT kind, status, business_date FROM acquisition_record ORDER BY business_date"))
                .extracting(row -> row.get("kind"), row -> row.get("status"),
                        row -> row.get("business_date").toString())
                .containsExactly(tuple("PURCHASE", "ACQUIRED", DAY.toString()),
                        tuple("REFUND", "ACQUIRED", NEXT_DAY.toString()));
        assertNoUnresolvedIssues();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"),
                tuple("NEGATIVE_PAYOUT", "OPEN"));
        assertLedgersIntact(before);
    }

    @Test
    void q10_requestAcceptedADayLateIsLoadedByDailyOrderAsLate() throws Exception {
        long paymentId = pay("O-1", 100_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        // 청구가 Mock에 도착하지 않는다
        doReturn(new AcquisitionSubmitResult.Unknown("미도달")).when(settlementGateway).submit(any());

        daily(DAY);

        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("UNKNOWN");
        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isZero();
        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"));
        assertUnresolvedDeposit();

        reset(settlementGateway);
        nextDay();
        daily(NEXT_DAY);

        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(issueRow("NOT_ACQUIRED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("ACQUISITION_LATE", "OPEN"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void q10b_requestAcceptedAfterFileWasFetchedIsLoadedNextDay() throws Exception {
        long paymentId = pay("O-1", 100_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        AtomicReference<AcquisitionSubmission> inFlight = new AtomicReference<>();
        doAnswer(invocation -> {
            inFlight.set(invocation.getArgument(0));
            return new AcquisitionSubmitResult.Unknown("timeout");
        }).when(settlementGateway).submit(any());
        submit(DAY);
        importFiles(DAY);
        reset(settlementGateway);
        // D의 파일을 받은 뒤에야 요청이 Mock에 도착한다. D는 닫혔으므로 D+1의 매입이 된다
        assertThat(settlementGateway.submit(inFlight.get()))
                .isEqualTo(new AcquisitionSubmitResult.Accepted(NEXT_DAY));
        reconcile(DAY);
        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"));
        assertUnresolvedDeposit();
        assertThat(count("SELECT COUNT(*) FROM acquisition_record")).isZero();

        nextDay();
        daily(NEXT_DAY);

        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject("SELECT business_date FROM acquisition_record", String.class))
                .isEqualTo(NEXT_DAY.toString());
        assertThat(issueRow("NOT_ACQUIRED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("ACQUISITION_LATE", "OPEN"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void f1_missingFileAndLostApprovalNeverShowsZeroIssues() throws Exception {
        // 설계 6장 A-1의 상태: 결제사에는 승인이 있는데 내부는 NOT_SENT로 확정했다
        long paymentId = payWithLostResponse("O-1");
        // 승인 유효 기한(5분)이 지나야 기록 없음이 확정 미처리가 된다
        testTime.advance(Duration.ofMinutes(6));
        failByLosingProviderRecord(paymentId);
        LedgerSnapshot before = snapshot();
        nextDay();
        doReturn(new SettlementFileResult.Unavailable("HTTP_500")).when(settlementGateway)
                .download(eq("A"), eq("transactions"), eq(DAY), anyLong());
        submit(DAY);
        postJob("IMPORT_TRANSACTIONS", DAY, "A")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_SOURCE_UNAVAILABLE"));
        runJob("IMPORT_PAYOUTS", DAY, "A");
        runJob("IMPORT_PAYOUTS", DAY, "B");
        runJob("IMPORT_ACQUISITIONS", DAY, "A");
        runJob("IMPORT_TRANSACTIONS", DAY, "B");
        runJob("IMPORT_ACQUISITIONS", DAY, "B");

        reconcile(DAY);

        assertUnresolved(tuple("SOURCE_FILE_MISSING", "WAITING"));
        assertUnresolvedDeposit();
        assertThat(issueRow("SOURCE_FILE_MISSING").get("source_ref"))
                .isEqualTo("FILE:TRANSACTIONS:A:" + DAY);

        nextDay();
        reconcile(DAY);

        assertUnresolved(tuple("SOURCE_FILE_MISSING", "OPEN"));
        assertUnresolvedDeposit();

        reset(settlementGateway);
        runJob("IMPORT_TRANSACTIONS", DAY, "A");
        // 파일을 적재했지만 대사 전이라 이슈는 그대로 남아 있다
        assertUnresolved(tuple("SOURCE_FILE_MISSING", "OPEN"));
        assertUnresolvedDeposit();
        reconcile(DAY);

        assertThat(issueRow("SOURCE_FILE_MISSING").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("INTERNAL_MISSING", "OPEN"));
        assertUnresolvedDeposit();
        assertThat(unresolved().getFirst().get("paymentId").longValue()).isEqualTo(paymentId);
        assertLedgersIntact(before);
    }

    @Test
    void q7_compositeAndCompensatedPaymentsRequestOnlyCardEntries() throws Exception {
        testPoints.earn(MEMBER_ID, 100_000, testTime.now().plus(Duration.ofDays(30)));
        testOrders.create("O-P", Channel.ONLINE, 8_000);
        paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-O-P", "O-P", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(8_000))), null));
        long composite = payComposite("O-C");
        long compensated = compensatedPayment("O-X");
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(DAY);

        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE attempt_id IS NULL")).isPositive();
        assertThat(jdbcTemplate.queryForList("SELECT payment_entry_id FROM acquisition_request", Long.class))
                .containsExactlyInAnyOrder(entryId(composite, "AUTHORIZE"), entryId(compensated, "AUTHORIZE"),
                        entryId(compensated, "CANCEL"));
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT amount FROM acquisition_request", Long.class))
                .containsExactly(80_000L);
        assertThat(requestStatus(composite, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(requestStatus(compensated, "AUTHORIZE")).isEqualTo("NETTED");
        assertThat(requestStatus(compensated, "CANCEL")).isEqualTo("NETTED");
        assertThat(acquiredSum("PURCHASE")).isEqualTo(80_000);
        assertNoUnresolvedIssues();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    private void uploadDeposit(LocalDate date, String bankTransactionId, String payoutRef, long amount)
            throws Exception {
        upload("DEPOSITS", BANK_ACCOUNT_REF, date,
                DepositFile.of(BANK_ACCOUNT_REF, date).row(bankTransactionId, payoutRef, amount).build());
    }

    private String payoutGroupId(String provider, LocalDate businessDate) {
        return jdbcTemplate.queryForObject(
                "SELECT payout_group_id FROM payout_record WHERE provider = ? AND business_date = ?",
                String.class, provider, businessDate);
    }

    private String payoutRef(LocalDate businessDate) {
        return PayoutRef.of("A", payoutGroupId("A", businessDate));
    }

    /** ①~⑤를 실행하되, A의 지급 예정 파일은 Mock에서 받아 고친 것을 ③ 대신 업로드한다. */
    private void dailyWithTamperedPayout(UnaryOperator<List<String>> change) throws Exception {
        submit(DAY);
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", DAY, provider);
        }
        upload("PAYOUTS", "A", DAY, CsvTamper.of(mockGateway.settlementFile("payouts", DAY))
                .replace(row -> true, change).build());
        runJob("IMPORT_PAYOUTS", DAY, "B");
        for (String provider : PROVIDERS) {
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }
        reconcile(DAY);
    }

    private static List<String> with(List<String> row, int column, String value) {
        List<String> changed = new ArrayList<>(row);
        changed.set(column, value);
        return changed;
    }

    /** A의 지급 예정 내려받기가 실패하는 동안의 하루 흐름 ①~⑤. */
    private void dailyWithoutPayoutsOfA(LocalDate businessDate) throws Exception {
        submit(businessDate);
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", businessDate, provider);
        }
        postJob("IMPORT_PAYOUTS", businessDate, "A")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_SOURCE_UNAVAILABLE"));
        runJob("IMPORT_PAYOUTS", businessDate, "B");
        for (String provider : PROVIDERS) {
            runJob("IMPORT_ACQUISITIONS", businessDate, provider);
        }
        reconcile(businessDate);
    }

    private void failPayoutDownloadOfA() {
        doReturn(new SettlementFileResult.Unavailable("HTTP_500")).when(settlementGateway)
                .download(eq("A"), eq("payouts"), any(), anyLong());
    }

    private long issueCount(String issueType) {
        return count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = ?", issueType);
    }

    private List<Object> amounts(String issueType) {
        Map<String, Object> row = issueRow(issueType);
        return Arrays.asList(row.get("expected_amount"), row.get("actual_amount"), row.get("difference"));
    }

    private String issueStatus(String issueType, String sourceRef) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM reconciliation_issue WHERE issue_type = ? AND source_ref = ?",
                String.class, issueType, sourceRef);
    }

    /** PDF p.13의 예시를 D+1에 ①~⑤까지 실행한 상태(S-2). */
    private LedgerSnapshot pdfExampleSettledOnNextDay() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        daily(DAY);
        return before;
    }

    @Test
    void s2_pdfExamplePayoutIs206850WithFee3150() throws Exception {
        LedgerSnapshot before = pdfExampleSettledOnNextDay();

        assertThat(jdbcTemplate.queryForList(
                "SELECT provider, business_date, expected_date, fee_amount, net_amount FROM payout_record"))
                .extracting(row -> row.get("provider"), row -> row.get("business_date").toString(),
                        row -> row.get("expected_date").toString(), row -> row.get("fee_amount"),
                        row -> row.get("net_amount"))
                .containsExactly(tuple("A", DAY.toString(), EXPECTED_DATE.toString(), 3_150L, 206_850L));
        assertThat(jdbcTemplate.queryForObject("SELECT completeness FROM import_file"
                + " WHERE source_type = 'ACQUISITIONS' AND source = 'A' AND business_date = ?", String.class, DAY))
                .isEqualTo("FINAL");
        assertUnresolved();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void t09a_noDepositWaitsUntilExpectedDateThenOpens() throws Exception {
        LedgerSnapshot before = pdfExampleSettledOnNextDay();
        Map<String, Object> first = issueRow("NOT_DEPOSITED");

        nextDay();
        reconcile(DAY);

        assertUnresolved();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));

        nextDay();
        reconcile(DAY);

        assertUnresolved();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "OPEN"));
        Map<String, Object> open = issueRow("NOT_DEPOSITED");
        assertThat(open.get("id")).isEqualTo(first.get("id"));
        assertThat(open.get("first_seen_at")).isEqualTo(first.get("first_seen_at"));
        assertLedgersIntact(before);
    }

    @Test
    void t09b_depositShortBy100WaitsThenOpens() throws Exception {
        LedgerSnapshot before = pdfExampleSettledOnNextDay();
        nextDay();
        uploadDeposit(EXPECTED_DATE, "BANK-TX-1", payoutRef(DAY), 206_750);

        reconcile(DAY);

        assertThat(issueRow("NOT_DEPOSITED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved();
        assertUnresolvedDeposit(tuple("DEPOSIT_SHORT", "WAITING"));

        nextDay();
        reconcile(DAY);

        assertUnresolved();
        assertUnresolvedDeposit(tuple("DEPOSIT_SHORT", "OPEN"));
        assertThat(amounts("DEPOSIT_SHORT")).containsExactly(206_850L, 206_750L, -100L);
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueCount("FEE_MISMATCH")).isZero();
        assertLedgersIntact(before);
    }

    @Test
    void t09b2_fullDepositLeavesNoUnresolvedIssue() throws Exception {
        LedgerSnapshot before = pdfExampleSettledOnNextDay();
        nextDay();
        uploadDeposit(EXPECTED_DATE, "BANK-TX-1", payoutRef(DAY), 206_850);

        reconcile(DAY);

        assertThat(issueRow("NOT_DEPOSITED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved();
        assertUnresolvedDeposit();
        assertLedgersIntact(before);
    }

    @Test
    void t09f_duplicatedDepositRowCountsOnce() throws Exception {
        LedgerSnapshot before = pdfExampleSettledOnNextDay();
        nextDay();
        String payoutRef = payoutRef(DAY);

        upload("DEPOSITS", BANK_ACCOUNT_REF, EXPECTED_DATE, DepositFile.of(BANK_ACCOUNT_REF, EXPECTED_DATE)
                .row("BANK-TX-1", payoutRef, 206_850)
                .row("BANK-TX-1", payoutRef, 206_850)
                .build());
        reconcile(DAY);

        assertThat(count("SELECT COUNT(*) FROM deposit_record")).isEqualTo(1);
        // 두 번 더해졌다면 DEPOSIT_OVER가 생긴다
        assertUnresolved();
        assertUnresolvedDeposit();
        assertLedgersIntact(before);
    }

    @Test
    void p1_feeTamperedPayoutIsFeeMismatchOnly() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();

        // 컬럼 3은 netAmount, 4는 feeAmount다
        dailyWithTamperedPayout(row -> with(with(row, 3, "206750"), 4, "3250"));

        assertUnresolved();
        assertUnresolvedDeposit(tuple("FEE_MISMATCH", "OPEN"), tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(amounts("FEE_MISMATCH")).containsExactly(3_150L, 3_250L, 100L);
        assertThat((String) issueRow("FEE_MISMATCH").get("detail")).contains("policyVersion=1;feeRate=0.015000");
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueRow("NOT_DEPOSITED").get("expected_amount")).isEqualTo(206_750L);
        assertLedgersIntact(before);
    }

    @Test
    void p2_netTamperedPayoutIsGrossMismatchOnly() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();

        dailyWithTamperedPayout(row -> with(row, 3, "196850"));

        assertUnresolved();
        assertUnresolvedDeposit(tuple("PAYOUT_GROSS_MISMATCH", "OPEN"), tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(amounts("PAYOUT_GROSS_MISMATCH")).containsExactly(210_000L, 200_000L, -10_000L);
        assertThat(issueCount("FEE_MISMATCH")).isZero();
        assertLedgersIntact(before);
    }

    @Test
    void p3_droppedAcquisitionGroupIsConsistent() throws Exception {
        PdfExample example = pdfExample();
        mockGateway.armAcquisitionFault(acquisitionRequestId(example.second()), "DROP", 0);
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(DAY);

        assertThat(jdbcTemplate.queryForList("SELECT fee_amount, net_amount FROM payout_record"))
                .extracting(row -> row.get("fee_amount"), row -> row.get("net_amount"))
                .containsExactly(tuple(1_500L, 98_500L));
        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"));
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertLedgersIntact(before);
    }

    /** P-10의 첫 대사까지: ② → ④(닫히기 전의 빈 파일) → ① → ③ → 대사. */
    private void reconcileWithAcquisitionsFetchedBeforePayouts() throws Exception {
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", DAY, provider);
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }
        submit(DAY);
        for (String provider : PROVIDERS) {
            runJob("IMPORT_PAYOUTS", DAY, provider);
        }
        reconcile(DAY);
    }

    private void assertWaitingForFinalAcquisitions() throws Exception {
        // 청구 두 건이 모두 결과를 기다린다
        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"), tuple("NOT_ACQUIRED", "WAITING"));
        assertUnresolvedDeposit(tuple("PAYOUT_UNVERIFIED", "WAITING"), tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueCount("FEE_MISMATCH")).isZero();
    }

    private void assertVerifiedWithoutMismatch() throws Exception {
        assertThat(issueRow("PAYOUT_UNVERIFIED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"));
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueCount("FEE_MISMATCH")).isZero();
    }

    @Test
    void p10_acquisitionsBeforePayoutsWaitsThenResolvesOnFinal() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();

        reconcileWithAcquisitionsFetchedBeforePayouts();

        assertWaitingForFinalAcquisitions();

        for (String provider : PROVIDERS) {
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }
        reconcile(DAY);

        assertVerifiedWithoutMismatch();
        assertLedgersIntact(before);
    }

    @Test
    void p10b_nextDailyRunFetchesFinalOfPreviousDay() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        reconcileWithAcquisitionsFetchedBeforePayouts();
        assertWaitingForFinalAcquisitions();

        nextDay();
        daily(NEXT_DAY);

        assertVerifiedWithoutMismatch();
        assertLedgersIntact(before);
    }

    @Test
    void p13_payoutDownloadFailingTwoDaysIsRecoveredByRerun() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        failPayoutDownloadOfA();
        nextDay();
        dailyWithoutPayoutsOfA(DAY);
        nextDay();
        dailyWithoutPayoutsOfA(NEXT_DAY);
        nextDay();
        reconcile(DAY);

        String missingFile = "FILE:PAYOUTS:A:" + DAY;
        String missingNextFile = "FILE:PAYOUTS:A:" + NEXT_DAY;
        assertUnresolved();
        assertUnresolvedDeposit(tuple("SOURCE_FILE_MISSING", "OPEN"), tuple("SOURCE_FILE_MISSING", "OPEN"),
                tuple("PAYOUT_MISSING", "OPEN"));
        assertThat(issueStatus("SOURCE_FILE_MISSING", missingFile)).isEqualTo("OPEN");

        reset(settlementGateway);
        runJob("IMPORT_PAYOUTS", DAY, "A");
        runJob("IMPORT_ACQUISITIONS", DAY, "A");
        reconcile(DAY);

        assertThat(issueStatus("SOURCE_FILE_MISSING", missingFile)).isEqualTo("RESOLVED");
        assertThat(issueRow("PAYOUT_MISSING").get("status")).isEqualTo("RESOLVED");
        assertThat(count("SELECT COUNT(*) FROM import_file WHERE source_type = 'ACQUISITIONS' AND source = 'A'"
                + " AND business_date = ? AND completeness = 'FINAL' AND status = 'LOADED'", DAY)).isEqualTo(1);
        // D+1의 지급 예정은 다시 받지 않았으므로 남고, 예정일이 지났으므로 미입금은 바로 OPEN이다
        assertThat(issueStatus("SOURCE_FILE_MISSING", missingNextFile)).isEqualTo("OPEN");
        assertUnresolved();
        assertUnresolvedDeposit(tuple("SOURCE_FILE_MISSING", "OPEN"), tuple("NOT_DEPOSITED", "OPEN"));
        assertThat(issueCount("PAYOUT_UNVERIFIED")).isZero();
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueCount("FEE_MISMATCH")).isZero();
        assertLedgersIntact(before);
    }

    @Test
    void p14_lateAcceptanceDuringPayoutOutageLandsInFetchedRange() throws Exception {
        PdfExample example = pdfExample();
        String late = acquisitionRequestId(example.second());
        LedgerSnapshot before = snapshot();
        failPayoutDownloadOfA();
        // 이 청구 하나만 Mock에 도착하지 않는다
        doAnswer(invocation -> {
            AcquisitionSubmission submission = invocation.getArgument(0);
            return submission.requestId().equals(late)
                    ? new AcquisitionSubmitResult.Unknown("미도달")
                    : invocation.callRealMethod();
        }).when(settlementGateway).submit(any());
        nextDay();
        dailyWithoutPayoutsOfA(DAY);
        nextDay();
        dailyWithoutPayoutsOfA(NEXT_DAY);
        assertUnresolved(tuple("NOT_ACQUIRED", "OPEN"));

        reset(settlementGateway);
        nextDay();
        LocalDate lateDate = DAY.plusDays(2);
        daily(lateDate);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT business_date FROM acquisition_record WHERE request_id = ?", String.class, late))
                .isEqualTo(lateDate.toString());
        assertThat(issueRow("NOT_ACQUIRED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("ACQUISITION_LATE", "OPEN"));
        // D의 지급 예정은 이 실행의 범위(D+1, D+2) 밖이라 남는다. D+2의 그룹은 예정일 전이다
        assertUnresolvedDeposit(tuple("SOURCE_FILE_MISSING", "OPEN"), tuple("PAYOUT_MISSING", "OPEN"),
                tuple("NOT_DEPOSITED", "WAITING"));
        assertLedgersIntact(before);
    }

    @Test
    void d1_heldPayoutThenDepositIsOver() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();

        // 컬럼 6은 status다
        dailyWithTamperedPayout(row -> with(row, 6, "HELD"));

        assertUnresolved();
        assertUnresolvedDeposit(tuple("PAYOUT_HELD", "OPEN"));
        assertThat(issueCount("NOT_DEPOSITED")).isZero();

        uploadDeposit(NEXT_DAY, "BANK-TX-1", payoutRef(DAY), 206_850);
        reconcile(DAY);

        assertUnresolved();
        assertUnresolvedDeposit(tuple("PAYOUT_HELD", "OPEN"), tuple("DEPOSIT_OVER", "OPEN"));
        assertLedgersIntact(before);
    }

    @Test
    void d4_refundOnlyDayIsNegativePayout() throws Exception {
        long paymentId = pay("O-1", 100_000);
        nextDay();
        daily(DAY);
        cancel(paymentId);
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(NEXT_DAY);

        assertUnresolved();
        assertUnresolvedDeposit(tuple("NOT_DEPOSITED", "WAITING"), tuple("NEGATIVE_PAYOUT", "OPEN"));
        String refundGroup = "PAYOUT:" + payoutRef(NEXT_DAY);
        assertThat(issueRow("NEGATIVE_PAYOUT").get("source_ref")).isEqualTo(refundGroup);
        // 미입금 대기는 D의 매입 그룹 것이고 환불 그룹에는 없다
        assertThat(issueRow("NOT_DEPOSITED").get("source_ref")).isEqualTo("PAYOUT:" + payoutRef(DAY));
        assertThat(issueCount("PAYOUT_GROSS_MISMATCH")).isZero();
        assertThat(issueCount("FEE_MISMATCH")).isZero();
        assertLedgersIntact(before);
    }

    @Test
    void d7_purchaseAndRefundInSameGroupNetZero() throws Exception {
        long paymentId = pay("O-1", 100_000);
        mockGateway.armAcquisitionFault(acquisitionRequestId(paymentId), "DELAY", 1);
        nextDay();
        daily(DAY);
        cancel(paymentId);
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(NEXT_DAY);

        assertThat(jdbcTemplate.queryForList("SELECT business_date, fee_amount, net_amount FROM payout_record"))
                .extracting(row -> row.get("business_date").toString(), row -> row.get("fee_amount"),
                        row -> row.get("net_amount"))
                .containsExactly(tuple(NEXT_DAY.toString(), 0L, 0L));
        assertUnresolved(tuple("ACQUISITION_LATE", "OPEN"));
        assertUnresolvedDeposit();
        assertLedgersIntact(before);
    }

    @Test
    void f2_missingFeeRuleIsReported() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        jdbcTemplate.update("DELETE FROM settlement_fee_rule WHERE version = '1' AND provider = 'A'");
        try {
            daily(DAY);

            assertUnresolved();
            assertUnresolvedDeposit(tuple("FEE_MISMATCH", "OPEN"), tuple("NOT_DEPOSITED", "WAITING"));
            assertThat((String) issueRow("FEE_MISMATCH").get("detail")).contains("NO_FEE_RULE");
            assertThat(issueRow("FEE_MISMATCH").get("expected_amount")).isNull();
            assertLedgersIntact(before);
        } finally {
            // 시드는 마이그레이션이 한 번만 넣으므로 실패해도 되돌린다
            jdbcTemplate.update("INSERT INTO settlement_fee_rule (version, provider, fee_rate)"
                    + " VALUES ('1', 'A', 0.015000)");
        }
    }

    // ---- 4c 영업일 마감 ----

    private static final String RUN_ITEMS = "items";
    private static final String RUN_LINES = "lines";

    /** ⑥ 영업일 마감. */
    private void close(LocalDate businessDate) throws Exception {
        runJob("CLOSE_SETTLEMENT", businessDate, null);
    }

    /** 결과를 단언하지 않는 마감 요청. */
    private ResultActions postClose(LocalDate businessDate) throws Exception {
        return postJob("CLOSE_SETTLEMENT", businessDate, null);
    }

    /** 결제사 B로만 가는 라우팅에서 결제하고 시드 정책으로 되돌린다. */
    private long payOnB(String orderRef, long amount) {
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        long paymentId = pay(orderRef, amount);
        routePolicies.restoreSeed();
        return paymentId;
    }

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder request) {
        return request.header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR);
    }

    private ResultActions postOps(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(authed(post(BASE + path)).contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body)));
    }

    private JsonNode query(String path) throws Exception {
        return jsonMapper.readTree(mockMvc.perform(authed(get(BASE + path)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void registerPolicy(String version, LocalDate effectiveFrom, String rateOfA, String rateOfB)
            throws Exception {
        postOps("/fee-policies", Map.of("version", version, "effectiveFrom", effectiveFrom.toString(),
                "rates", List.of(Map.of("provider", "A", "feeRate", new BigDecimal(rateOfA)),
                        Map.of("provider", "B", "feeRate", new BigDecimal(rateOfB))),
                "reason", REASON))
                .andExpect(status().isCreated());
    }

    private void recordAdjustment(String ref, String provider, String groupId, long amount) throws Exception {
        postOps("/adjustments", Map.of("adjustmentRef", ref, "provider", provider, "payoutGroupId", groupId,
                "amount", amount, "reason", REASON))
                .andExpect(status().isCreated());
    }

    /** @param adjustmentRef 관련 조정이 없으면 null */
    private void closeIssue(long issueId, String adjustmentRef) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reason", REASON);
        body.put("adjustmentRef", adjustmentRef);
        postOps("/issues/" + issueId + "/close", body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    private long issueId(String issueType, String sourceRef) {
        return count("SELECT id FROM reconciliation_issue WHERE issue_type = ? AND source_ref = ?", issueType,
                sourceRef);
    }

    private String groupRef(String provider) {
        return "PAYOUT:" + PayoutRef.of(provider, payoutGroupId(provider, DAY));
    }

    /** 회차 행에 그 회차의 항목과 구성 거래 행을 붙인 것. 뒤에 바뀌지 않았는지 비교하는 데 쓴다. */
    private Map<String, Object> runRow(LocalDate businessDate, int revision) {
        Map<String, Object> row = new LinkedHashMap<>(jdbcTemplate.queryForMap(
                "SELECT * FROM settlement_run WHERE business_date = ? AND revision = ?", businessDate, revision));
        row.put(RUN_ITEMS, jdbcTemplate.queryForList(
                "SELECT * FROM settlement_item WHERE run_id = ? ORDER BY id", row.get("id")));
        row.put(RUN_LINES, jdbcTemplate.queryForList("SELECT l.* FROM settlement_item_line l"
                + " JOIN settlement_item i ON i.id = l.item_id WHERE i.run_id = ? ORDER BY l.id", row.get("id")));
        return row;
    }

    private void assertRunUnchanged(Map<String, Object> runRowBefore) {
        assertThat(runRow(LocalDate.parse(runRowBefore.get("business_date").toString()),
                (Integer) runRowBefore.get("revision"))).isEqualTo(runRowBefore);
    }

    private Map<String, Object> targetRow(LocalDate businessDate, int revision, String provider) {
        return jdbcTemplate.queryForMap("SELECT t.disposition, t.exclusion_reason, t.open_issue_count,"
                + " t.closed_issue_count, t.processed FROM settlement_run_target t JOIN settlement_run r"
                + " ON r.id = t.run_id WHERE r.business_date = ? AND r.revision = ? AND t.provider = ?",
                businessDate, revision, provider);
    }

    private void assertExcluded(LocalDate businessDate, int revision, String provider, String reason) {
        assertThat(targetRow(businessDate, revision, provider))
                .containsEntry("disposition", "EXCLUDED").containsEntry("exclusion_reason", reason);
    }

    private List<String> providersOfItems(LocalDate businessDate, int revision) {
        return jdbcTemplate.queryForList("SELECT i.provider FROM settlement_item i JOIN settlement_run r"
                + " ON r.id = i.run_id WHERE r.business_date = ? AND r.revision = ? ORDER BY i.provider",
                String.class, businessDate, revision);
    }

    private Map<String, Object> groupItem(String provider) {
        return jdbcTemplate.queryForMap("SELECT * FROM settlement_item WHERE kind = 'GROUP' AND provider = ?",
                provider);
    }

    private long runCount() {
        return count("SELECT COUNT(*) FROM settlement_run");
    }

    /** 마감 시나리오의 공통 검사. */
    private void assertCloseInvariants(LedgerSnapshot before) {
        assertLedgersIntact(before);
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
    }

    /** S-3의 ⑤까지: A는 PDF 예시, B는 80,000원 한 건. */
    private LedgerSnapshot bothProvidersSettled() throws Exception {
        pdfExample();
        payOnB("O-B", 80_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        daily(DAY);
        return before;
    }

    /** S-3: 두 결제사를 D의 1회차로 마감한 상태. */
    private LedgerSnapshot closedDayWithBothProviders() throws Exception {
        LedgerSnapshot before = bothProvidersSettled();
        close(DAY);
        return before;
    }

    private void addExpectedLines(ExpectedSnapshot expected, String provider) {
        jdbcTemplate.query("SELECT external_acquisition_id, request_id, kind, amount FROM acquisition_record"
                + " WHERE provider = ? AND status = 'ACQUIRED'", rs -> {
                    expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"),
                            rs.getString("kind"), rs.getLong("amount"), rs.getLong("amount"), true, null);
                }, provider);
    }

    /** S-3의 1회차 해시. 금액은 시나리오의 값이고 외부 ID만 적재한 행에서 읽는다. */
    private String expectedS3Hash() {
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1")
                .group("A", payoutGroupId("A", DAY), EXPECTED_DATE, "SCHEDULED", 210_000, 0, 210_000, "0.015",
                        3_150, 206_850, 3_150, 210_000, 206_850, 0);
        addExpectedLines(expected, "A");
        expected.group("B", payoutGroupId("B", DAY), EXPECTED_DATE, "SCHEDULED", 80_000, 0, 80_000, "0.015",
                1_200, 78_800, 1_200, 80_000, 78_800, 0);
        addExpectedLines(expected, "B");
        return expected.hash();
    }

    private String storedHash(int revision) {
        return jdbcTemplate.queryForObject("SELECT snapshot_hash FROM settlement_run WHERE revision = ?",
                String.class, revision);
    }

    @Test
    void s3_dailyCloseConfirmsBothProvidersWithExpectedHash() throws Exception {
        LedgerSnapshot before = closedDayWithBothProviders();

        Map<String, Object> run = runRow(DAY, 1);
        assertThat(run).containsEntry("status", "CLOSED").containsEntry("policy_version", "1")
                .containsEntry("item_count", 2);
        assertThat(providersOfItems(DAY, 1)).containsExactly("A", "B");
        assertThat(groupItem("A")).containsEntry("our_net", 210_000L).containsEntry("policy_version", "1")
                .containsEntry("fee_rate", new BigDecimal("0.015000")).containsEntry("our_fee", 3_150L)
                .containsEntry("expected_deposit", 206_850L);
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isEqualTo(3);
        assertThat(storedHash(1)).isEqualTo(expectedS3Hash());

        JsonNode listed = query("/closes?businessDate=" + DAY);
        assertThat(listed.get("total").asLong()).isEqualTo(1);
        assertThat(listed.get("items").get(0).get("status").asString()).isEqualTo("CLOSED");
        assertThat(listed.get("items").get(0).get("snapshotHash").asString()).isEqualTo(expectedS3Hash());
        JsonNode detail = query("/closes/items/detail?provider=A&payoutGroupId=" + payoutGroupId("A", DAY));
        assertThat(detail.get("run").get("revision").asInt()).isEqualTo(1);
        assertThat(detail.get("item").get("ourNet").asLong()).isEqualTo(210_000);
        assertThat(detail.get("item").get("ourFee").asLong()).isEqualTo(3_150);
        assertThat(detail.get("item").get("expectedDeposit").asLong()).isEqualTo(206_850);
        assertThat(detail.get("lines").size()).isEqualTo(2);
        assertThat(detail.get("adjustments").size()).isZero();
        assertCloseInvariants(before);
    }

    @Test
    void t10e_secondCloseCreatesNoRun() throws Exception {
        LedgerSnapshot before = closedDayWithBothProviders();
        Map<String, Object> first = runRow(DAY, 1);

        postClose(DAY).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.counts.candidates").value(0))
                .andExpect(jsonPath("$.counts.included").value(0))
                .andExpect(jsonPath("$.counts.adjustments").value(0))
                .andExpect(jsonPath("$.counts.lines").value(0))
                .andExpect(jsonPath("$.counts.settlementRunId").doesNotExist());

        assertThat(runCount()).isEqualTo(1);
        assertRunUnchanged(first);
        assertCloseInvariants(before);
    }

    @Test
    void c1c2_groupWithOpenIssueWaitsForNextRevision() throws Exception {
        pdfExample();
        payOnB("O-B", 80_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        // A의 순액을 바꿔 지급 대상액이 순매입액보다 10,000원 적게 만든다
        dailyWithTamperedPayout(row -> with(row, 3, "196850"));

        close(DAY);

        assertThat(providersOfItems(DAY, 1)).containsExactly("B");
        assertExcluded(DAY, 1, "A", "OPEN_ISSUE");
        assertThat(targetRow(DAY, 1, "A")).containsEntry("open_issue_count", 1);
        Map<String, Object> first = runRow(DAY, 1);

        closeIssue(issueId("PAYOUT_GROSS_MISMATCH", groupRef("A")), null);
        close(DAY);

        assertThat(providersOfItems(DAY, 2)).containsExactly("A");
        assertThat(groupItem("A")).containsEntry("our_net", 210_000L).containsEntry("payout_gross", 200_000L)
                .containsEntry("closed_issue_count", 1);
        assertRunUnchanged(first);
        assertCloseInvariants(before);
    }

    @Test
    void c5_partialOnlyGroupIsNotClosedByManualClose() throws Exception {
        pdfExample();
        // B는 확정되게 해 A의 제외 사유가 회차의 대상에 남게 한다
        payOnB("O-B", 80_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        reconcileWithAcquisitionsFetchedBeforePayouts();
        runJob("IMPORT_ACQUISITIONS", DAY, "B");
        nextDay();
        nextDay();
        reconcile(DAY);
        assertThat(issueStatus("PAYOUT_UNVERIFIED", groupRef("A"))).isEqualTo("OPEN");

        closeIssue(issueId("PAYOUT_UNVERIFIED", groupRef("A")), null);

        JsonNode candidate = query("/closes/candidates?businessDate=" + DAY).get("candidates").get(0);
        assertThat(candidate.get("provider").asString()).isEqualTo("A");
        assertThat(candidate.get("included").asBoolean()).isFalse();
        assertThat(candidate.get("exclusionReason").asString()).isEqualTo("NOT_FINAL");

        close(DAY);

        assertExcluded(DAY, 1, "A", "NOT_FINAL");
        assertThat(providersOfItems(DAY, 1)).containsExactly("B");
        assertCloseInvariants(before);
    }

    @Test
    void c8_heldPayoutClosesAfterManualClose() throws Exception {
        pdfExample();
        payOnB("O-B", 80_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        // 컬럼 6은 status다
        dailyWithTamperedPayout(row -> with(row, 6, "HELD"));
        assertThat(issueStatus("PAYOUT_HELD", groupRef("A"))).isEqualTo("OPEN");

        close(DAY);

        assertExcluded(DAY, 1, "A", "OPEN_ISSUE");
        assertThat(providersOfItems(DAY, 1)).containsExactly("B");

        closeIssue(issueId("PAYOUT_HELD", groupRef("A")), null);
        close(DAY);

        assertThat(providersOfItems(DAY, 2)).containsExactly("A");
        assertThat(groupItem("A")).containsEntry("payout_status", "HELD").containsEntry("expected_deposit", 0L)
                .containsEntry("closed_issue_count", 1);
        assertCloseInvariants(before);
    }

    @Test
    void c9_providerWithoutRateIsExcluded() throws Exception {
        pdfExample();
        payOnB("O-B", 80_000);
        LedgerSnapshot before = snapshot();
        nextDay();
        // 기반 클래스가 다음 테스트 전에 시드를 되돌린다
        jdbcTemplate.update("DELETE FROM settlement_fee_rule WHERE version = '1' AND provider = 'B'");
        daily(DAY);
        assertThat(issueStatus("FEE_MISMATCH", groupRef("B"))).isEqualTo("OPEN");

        close(DAY);

        // 미해결 이슈도 있지만 요율 없음이 앞 순서다
        assertExcluded(DAY, 1, "B", "NO_FEE_RULE");
        assertThat(targetRow(DAY, 1, "B")).containsEntry("open_issue_count", 1);
        assertThat(providersOfItems(DAY, 1)).containsExactly("A");
        assertCloseInvariants(before);
    }

    @Test
    void c10_closeBeforeReconcileOrAfterUploadIsNotReady() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        submit(DAY);
        importFiles(DAY);

        postClose(DAY).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_CLOSE_NOT_READY"))
                .andExpect(jsonPath("$.unmet[0]").value("NO_RECONCILE_OF_DATE"));
        assertThat(runCount()).isZero();

        reconcile(DAY);
        uploadDeposit(NEXT_DAY, "BANK-TX-1", payoutRef(DAY), 206_850);

        postClose(DAY).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_CLOSE_NOT_READY"))
                .andExpect(jsonPath("$.unmet[0]").value("JOB_AFTER_RECONCILE"))
                .andExpect(jsonPath("$.unmet[1]").value("UNRECONCILED_FILE"));
        assertThat(runCount()).isZero();
        assertCloseInvariants(before);
    }

    @Test
    void t11a_closedRunSurvivesRetroactivePolicy() throws Exception {
        LedgerSnapshot before = closedDayWithBothProviders();
        Map<String, Object> first = runRow(DAY, 1);

        registerPolicy("2", DAY, "0.02", "0.02");

        assertRunUnchanged(first);
        reconcile(DAY);

        assertRunUnchanged(first);
        assertThat(storedHash(1)).isEqualTo(expectedS3Hash());
        assertThat(issueCount("FEE_MISMATCH")).isZero();
        JsonNode group = query("/payout-groups/detail?provider=A&payoutGroupId=" + payoutGroupId("A", DAY));
        assertThat(group.get("policyVersion").asString()).isEqualTo("1");
        assertThat(group.get("feeRate").decimalValue()).isEqualByComparingTo("0.015");
        assertCloseInvariants(before);
    }

    @Test
    void t11b_registeredPolicyBlocksCloseUntilReconciled() throws Exception {
        LedgerSnapshot before = bothProvidersSettled();
        nextDay();
        upload("DEPOSITS", BANK_ACCOUNT_REF, EXPECTED_DATE, DepositFile.of(BANK_ACCOUNT_REF, EXPECTED_DATE)
                .row("BANK-TX-1", payoutRef(DAY), 206_850)
                .row("BANK-TX-2", PayoutRef.of("B", payoutGroupId("B", DAY)), 78_800)
                .build());
        reconcile(DAY);
        assertThat(unresolvedOfAllStages()).isEmpty();

        registerPolicy("2", DAY, "0.02", "0.02");

        postClose(DAY).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_CLOSE_NOT_READY"))
                .andExpect(jsonPath("$.unmet[0]").value("UNRECONCILED_POLICY"));

        // 새 원천도 청구 변화도 없으므로 D의 그룹은 정책 등록만으로 다시 평가된다
        reconcile(NEXT_DAY);

        assertThat(issueStatus("FEE_MISMATCH", groupRef("A"))).isEqualTo("OPEN");
        assertThat(issueStatus("FEE_MISMATCH", groupRef("B"))).isEqualTo("OPEN");
        Map<String, Object> feeOfA = jdbcTemplate.queryForMap("SELECT expected_amount, actual_amount, detail"
                + " FROM reconciliation_issue WHERE issue_type = 'FEE_MISMATCH' AND source_ref = ?", groupRef("A"));
        assertThat(feeOfA).containsEntry("expected_amount", 4_200L).containsEntry("actual_amount", 3_150L);
        assertThat((String) feeOfA.get("detail")).contains("policyVersion=2");

        postClose(DAY).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.counts.candidates").value(2))
                .andExpect(jsonPath("$.counts.included").value(0))
                .andExpect(jsonPath("$.counts.excluded").value(2))
                .andExpect(jsonPath("$.counts.adjustments").value(0))
                .andExpect(jsonPath("$.counts.lines").value(0));
        assertThat(query("/closes/candidates?businessDate=" + DAY).get("candidates").valueStream()
                .map(candidate -> candidate.get("exclusionReason").asString()))
                .containsExactly("OPEN_ISSUE", "OPEN_ISSUE");
        assertThat(runCount()).isZero();
        assertCloseInvariants(before);
    }

    @Test
    void t11bPrime_closedFeeMismatchReopensUnderNewPolicy() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        // 컬럼 3은 netAmount, 4는 feeAmount다. 지급 대상액은 그대로다
        dailyWithTamperedPayout(row -> with(with(row, 3, "206750"), 4, "3250"));
        assertThat(amounts("FEE_MISMATCH")).containsExactly(3_150L, 3_250L, 100L);
        long issueId = issueId("FEE_MISMATCH", groupRef("A"));

        closeIssue(issueId, null);
        registerPolicy("2", DAY, "0.02", "0.02");
        reconcile(DAY);

        assertThat(issueStatus("FEE_MISMATCH", groupRef("A"))).isEqualTo("OPEN");
        assertThat(amounts("FEE_MISMATCH")).containsExactly(4_200L, 3_250L, -950L);
        assertThat(query("/issues/" + issueId).get("closures").size()).isEqualTo(1);
        assertCloseInvariants(before);
    }

    /**
     * T11-c의 ⑥ 전까지: S-3 뒤 A에 100원 적게 입금해 DEPOSIT_SHORT가 OPEN이 되고, 조정을 기록해 그 조정으로
     * 이슈를 종결한다. B는 전액 입금한다.
     */
    private LedgerSnapshot depositShortClosedByAdjustment() throws Exception {
        LedgerSnapshot before = closedDayWithBothProviders();
        nextDay();
        upload("DEPOSITS", BANK_ACCOUNT_REF, EXPECTED_DATE, DepositFile.of(BANK_ACCOUNT_REF, EXPECTED_DATE)
                .row("BANK-TX-1", payoutRef(DAY), 206_750)
                .row("BANK-TX-2", PayoutRef.of("B", payoutGroupId("B", DAY)), 78_800)
                .build());
        nextDay();
        reconcile(DAY);
        assertThat(issueStatus("DEPOSIT_SHORT", groupRef("A"))).isEqualTo("OPEN");
        assertThat(amounts("DEPOSIT_SHORT")).containsExactly(206_850L, 206_750L, -100L);

        recordAdjustment("ADJ-1", "A", payoutGroupId("A", DAY), -100);
        closeIssue(issueId("DEPOSIT_SHORT", groupRef("A")), "ADJ-1");
        return before;
    }

    @Test
    void t11c_depositShortIsAdjustedClosedAndConfirmedLater() throws Exception {
        LedgerSnapshot before = depositShortClosedByAdjustment();
        Map<String, Object> first = runRow(DAY, 1);
        long issueId = issueId("DEPOSIT_SHORT", groupRef("A"));
        JsonNode closure = query("/issues/" + issueId).get("closures").get(0);
        assertThat(closure.get("reason").asString()).isEqualTo(REASON);
        assertThat(closure.get("adjustmentRef").asString()).isEqualTo("ADJ-1");
        assertThat(closure.get("closedBy").asString()).isEqualTo(OPERATOR);

        reconcile(DAY);

        assertThat(issueStatus("DEPOSIT_SHORT", groupRef("A"))).isEqualTo("CLOSED");

        close(DAY);

        assertThat(jdbcTemplate.queryForList("SELECT i.kind, i.adjustment_ref, i.amount FROM settlement_item i"
                + " JOIN settlement_run r ON r.id = i.run_id WHERE r.revision = 2"))
                .extracting(row -> row.get("kind"), row -> row.get("adjustment_ref"), row -> row.get("amount"))
                .containsExactly(tuple("ADJUSTMENT", "ADJ-1", -100L));
        assertRunUnchanged(first);
        assertThat(storedHash(1)).isEqualTo(expectedS3Hash());
        assertCloseInvariants(before);
    }

    @Test
    void t11d_closedIssueReopensWhenAmountChanges() throws Exception {
        LedgerSnapshot before = depositShortClosedByAdjustment();
        uploadDeposit(DAY.plusDays(3), "BANK-TX-3", payoutRef(DAY), 50);

        reconcile(DAY);

        assertThat(issueStatus("DEPOSIT_SHORT", groupRef("A"))).isEqualTo("OPEN");
        assertThat(amounts("DEPOSIT_SHORT")).containsExactly(206_850L, 206_800L, -50L);
        assertThat(query("/issues/" + issueId("DEPOSIT_SHORT", groupRef("A"))).get("closures").size())
                .isEqualTo(1);
        assertCloseInvariants(before);
    }

    @Test
    void m5_groupLeftUnmatchedByV10IsClosedManually() throws Exception {
        pdfExample();
        LedgerSnapshot before = snapshot();
        nextDay();
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", DAY, provider);
        }
        submit(DAY);
        // 지급 예정보다 먼저 받은 매입 결과(PARTIAL)를 V10 이전 적재분처럼 만든 뒤 FINAL을 다시 받는다
        for (String provider : PROVIDERS) {
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }
        jdbcTemplate.update("UPDATE acquisition_record SET original_ext_tx_id = NULL, payout_group_id = NULL");
        for (String provider : PROVIDERS) {
            runJob("IMPORT_PAYOUTS", DAY, provider);
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }
        reconcile(DAY);
        assertThat(issueCount("SOURCE_CONFLICT")).isEqualTo(2);
        assertThat(amounts("PAYOUT_GROSS_MISMATCH")).containsExactly(0L, 210_000L, 210_000L);
        String groupRef = groupRef("A");

        closeIssue(issueId("PAYOUT_GROSS_MISMATCH", groupRef), null);
        close(DAY);

        assertThat(providersOfItems(DAY, 1)).containsExactly("A");
        assertThat(groupItem("A")).containsEntry("our_net", 0L).containsEntry("payout_gross", 210_000L)
                .containsEntry("payout_net", 206_850L).containsEntry("payout_fee", 3_150L);
        assertThat(count("SELECT COUNT(*) FROM settlement_item_line")).isZero();
        assertCloseInvariants(before);
    }

    private List<Long> sourceRowCounts() {
        return Stream.of("settlement_job_run", "import_file", "provider_transaction_record", "acquisition_record",
                        "payout_record", "deposit_record", "acquisition_request", "reconciliation_issue")
                .map(table -> count("SELECT COUNT(*) FROM " + table))
                .toList();
    }

    @Test
    void refundOnlyGroupClosesAfterManualCloseOfNegativePayout() throws Exception {
        long paymentId = pay("O-1", 100_000);
        nextDay();
        daily(DAY);
        cancel(paymentId);
        LedgerSnapshot before = snapshot();
        nextDay();
        daily(NEXT_DAY);
        String refundGroup = "PAYOUT:" + payoutRef(NEXT_DAY);
        assertThat(issueStatus("NEGATIVE_PAYOUT", refundGroup)).isEqualTo("OPEN");

        closeIssue(issueId("NEGATIVE_PAYOUT", refundGroup), null);
        close(NEXT_DAY);

        String groupId = payoutGroupId("A", NEXT_DAY);
        assertThat(providersOfItems(NEXT_DAY, 1)).containsExactly("A");
        Map<String, Object> item = groupItem("A");
        assertThat(item).containsEntry("payout_group_id", groupId).containsEntry("purchase_sum", 0L)
                .containsEntry("refund_sum", 100_000L).containsEntry("our_net", -100_000L)
                .containsEntry("our_fee", 0L).containsEntry("expected_deposit", 0L)
                .containsEntry("closed_issue_count", 1);
        Map<String, Object> line = jdbcTemplate.queryForMap("SELECT * FROM settlement_item_line WHERE item_id = ?",
                item.get("id"));
        assertThat(line).containsEntry("kind", "REFUND").containsEntry("counted", true);
        ExpectedSnapshot expected = ExpectedSnapshot.of(NEXT_DAY, 1, "1")
                .group("A", groupId, NEXT_DAY.plusDays(2), "SCHEDULED", 0, 100_000, -100_000, "0.015", 0, -100_000, 0,
                        -100_000, 0, 1);
        jdbcTemplate.query("SELECT external_acquisition_id, request_id FROM acquisition_record"
                + " WHERE kind = 'REFUND' AND status = 'ACQUIRED'", rs -> {
                    expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"), "REFUND",
                            100_000, 100_000L, true, null);
                });
        assertThat(storedHash(1)).isEqualTo(expected.hash());
        assertCloseInvariants(before);
    }

    private void assertCloseInProgress(ResultActions result) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SETTLEMENT_CLOSE_IN_PROGRESS"));
    }

    @Test
    void t10c_preparedRunBlocksDailyJobsUntilResumed() throws Exception {
        LedgerSnapshot before = bothProvidersSettled();
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));

        // 처리기가 없는 예외는 응답이 되지 않고 perform이 던진다
        assertThatThrownBy(() -> postClose(DAY)).hasRootCauseMessage("중단");

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run"
                + " WHERE job_type = 'CLOSE_SETTLEMENT'", String.class)).isEqualTo("FAILED");
        assertThat(runRow(DAY, 1)).containsEntry("status", "PREPARED");
        long runId = count("SELECT id FROM settlement_run");
        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM settlement_run_target WHERE disposition = 'INCLUDED'"
                + " AND processed = FALSE")).isEqualTo(1);
        List<Long> counts = sourceRowCounts();

        assertCloseInProgress(postJob("SUBMIT_ACQUISITION", DAY, "A"));
        assertCloseInProgress(postJob("IMPORT_TRANSACTIONS", DAY, "A"));
        assertCloseInProgress(mockMvc.perform(authed(post(BASE + "/source-files"))
                .queryParam("type", "DEPOSITS").queryParam("source", BANK_ACCOUNT_REF)
                .queryParam("businessDate", NEXT_DAY.toString()).queryParam("reason", REASON)
                .contentType("text/csv").content(DepositFile.of(BANK_ACCOUNT_REF, NEXT_DAY)
                        .row("BANK-TX-1", payoutRef(DAY), 206_850).build())));
        assertCloseInProgress(postJob("RECONCILE", DAY, null));
        assertCloseInProgress(postClose(DAY.minusDays(1)));
        assertThat(sourceRowCounts()).isEqualTo(counts);

        reset(hooks);
        close(DAY);

        assertThat(runCount()).isEqualTo(1);
        assertThat(count("SELECT id FROM settlement_run")).isEqualTo(runId);
        assertThat(runRow(DAY, 1)).containsEntry("status", "CLOSED");
        assertThat(storedHash(1)).isEqualTo(expectedS3Hash());
        assertCloseInvariants(before);
    }

    // ---- 6b 부분 취소의 정산 ----

    /** 품목 하나를 취소한다. 설계 5.2의 예시에서 A는 카드 39,000원, B는 카드 26,000원이다. */
    private void cancelItem(long paymentId, String itemRef) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + paymentId + "-" + itemRef, paymentId,
                List.of(itemRef)));
        assertThat(paymentStatus(paymentId)).isIn("PAID", "CANCELED");
    }

    /** 결제의 카드 원장에 만든 매입 청구. "종류:금액:상태"이고 만든 순서다. */
    private List<String> requestRows(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT CONCAT(r.kind, ':', r.amount, ':', r.status) FROM acquisition_request r
                JOIN payment_entry e ON e.id = r.payment_entry_id JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? ORDER BY r.id""", String.class, paymentId);
    }

    /** 지급 그룹의 예정 입금액을 은행 입금 파일로 올린다. 입금이 0 이하인 그룹은 빼고 올린다. */
    private void depositPayoutsOfA(LocalDate businessDate) throws Exception {
        Map<String, Object> payout = jdbcTemplate.queryForMap("SELECT expected_date, net_amount FROM payout_record"
                + " WHERE provider = 'A' AND business_date = ?", businessDate);
        uploadDeposit(LocalDate.parse(payout.get("expected_date").toString()), "BANK-TX-" + businessDate,
                payoutRef(businessDate), (long) payout.get("net_amount"));
    }

    /**
     * 지급 그룹 "영업일:지급 순액:수수료". 모든 그룹에서 지급 순액 + 수수료 = 매입 완료된 매입액 - 환불액이고,
     * 입금액 = 지급 순액인지 함께 확인한다.
     */
    private List<String> balancedPayouts() {
        List<String> groups = new ArrayList<>();
        for (Map<String, Object> payout : jdbcTemplate.queryForList(
                "SELECT provider, payout_group_id, business_date, net_amount, fee_amount FROM payout_record"
                        + " ORDER BY business_date, provider")) {
            long net = (long) payout.get("net_amount");
            long fee = (long) payout.get("fee_amount");
            assertThat(net + fee).isEqualTo(count("SELECT COALESCE(SUM(IF(kind = 'PURCHASE', amount, -amount)), 0)"
                    + " FROM acquisition_record WHERE status = 'ACQUIRED' AND provider = ? AND payout_group_id = ?",
                    payout.get("provider"), payout.get("payout_group_id")));
            String ref = PayoutRef.of((String) payout.get("provider"), (String) payout.get("payout_group_id"));
            assertThat(count("SELECT COALESCE(SUM(amount), 0) FROM deposit_record WHERE payout_ref = ?", ref))
                    .isEqualTo(net);
            groups.add(payout.get("business_date") + ":" + net + ":" + fee);
        }
        return groups;
    }

    /** 영업일들의 입금을 올리고 대사, 마감까지 한 뒤 열린 이슈가 없고 모든 그룹이 마감됐는지 확인한다. */
    private void depositAndClose(LocalDate... businessDates) throws Exception {
        for (LocalDate businessDate : businessDates) {
            depositPayoutsOfA(businessDate);
        }
        for (LocalDate businessDate : businessDates) {
            reconcile(businessDate);
        }
        for (LocalDate businessDate : businessDates) {
            close(businessDate);
        }
        assertThat(unresolvedOfAllStages()).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM settlement_item WHERE kind = 'GROUP'"))
                .isEqualTo(count("SELECT COUNT(*) FROM payout_record"))
                .isEqualTo(businessDates.length);
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT status FROM settlement_run", String.class))
                .containsExactly("CLOSED");
    }

    @Test
    void c15_partialCancelBeforeAcquisitionStillClaimsTheRest() throws Exception {
        long example = paidExample("O-E");
        pay("O-M", 100_000);
        cancelItem(example, "B");
        LedgerSnapshot before = snapshot();
        nextDay();

        // 첫 실행은 매입을 보내고 환불을 미룬다. 둘째 실행이 환불을 만든다
        submit(DAY);
        submit(DAY);

        assertThat(requestRows(example))
                .containsExactly("PURCHASE:65000:ACCEPTED", "REFUND:26000:ACCEPTED");
        importFiles(DAY);
        reconcile(DAY);
        nextDay();
        depositAndClose(DAY);
        // 매입 165,000원 - 환불 26,000원 = 139,000원
        assertThat(balancedPayouts()).containsExactly(DAY + ":136915:2085");
        assertLedgersIntact(before);
    }

    @Test
    void c15_partialCancelAfterAcquisitionIsRefunded() throws Exception {
        long example = paidExample("O-E");
        nextDay();
        daily(DAY);
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED");
        cancelItem(example, "B");
        pay("O-M", 100_000);
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(NEXT_DAY);

        assertThat(requestRows(example))
                .containsExactly("PURCHASE:65000:ACCEPTED", "REFUND:26000:ACCEPTED");
        nextDay();
        depositAndClose(DAY, NEXT_DAY);
        assertThat(balancedPayouts()).containsExactly(DAY + ":64025:975", NEXT_DAY + ":72890:1110");
        assertLedgersIntact(before);
    }

    @Test
    void c15_stepwiseFullCancelBeforeAcquisitionIsNetted() throws Exception {
        long example = paidExample("O-E");
        pay("O-M", 100_000);
        cancelItem(example, "B");
        cancelItem(example, "A");
        assertThat(paymentStatus(example)).isEqualTo("CANCELED");
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(DAY);

        assertThat(requestRows(example)).containsExactlyInAnyOrder("PURCHASE:65000:NETTED",
                "REFUND:26000:NETTED", "REFUND:39000:NETTED");
        nextDay();
        depositAndClose(DAY);
        assertThat(balancedPayouts()).containsExactly(DAY + ":98500:1500");
        assertLedgersIntact(before);
    }

    @Test
    void c15_mixedCancelsReconcileThroughDepositAndClose() throws Exception {
        long partialBefore = paidExample("O-1");
        long partialAfter = paidExample("O-2");
        long stepwise = paidExample("O-3");
        long canceledAtOnce = pay("O-4", 30_000);
        pay("O-5", 200_000);
        cancelItem(partialBefore, "B");
        cancelItem(stepwise, "B");
        cancelItem(stepwise, "A");
        cancel(canceledAtOnce);
        nextDay();
        submit(DAY);
        daily(DAY);
        cancelItem(partialAfter, "B");
        pay("O-6", 200_000);
        LedgerSnapshot before = snapshot();
        nextDay();

        submit(NEXT_DAY);
        daily(NEXT_DAY);

        assertThat(requestRows(partialBefore))
                .containsExactly("PURCHASE:65000:ACCEPTED", "REFUND:26000:ACCEPTED");
        assertThat(requestRows(partialAfter))
                .containsExactly("PURCHASE:65000:ACCEPTED", "REFUND:26000:ACCEPTED");
        assertThat(requestRows(stepwise)).containsExactlyInAnyOrder("PURCHASE:65000:NETTED",
                "REFUND:26000:NETTED", "REFUND:39000:NETTED");
        assertThat(requestRows(canceledAtOnce))
                .containsExactlyInAnyOrder("PURCHASE:30000:NETTED", "REFUND:30000:NETTED");
        nextDay();
        depositAndClose(DAY, NEXT_DAY);
        // D: 65,000 + 65,000 + 200,000 - 26,000 = 304,000원. D+1: 200,000 - 26,000 = 174,000원
        assertThat(balancedPayouts()).containsExactly(DAY + ":299440:4560", NEXT_DAY + ":171390:2610");
        assertLedgersIntact(before);
    }

    @Test
    void c15a_lostPurchaseResponseIsNotNetted() throws Exception {
        long example = paidExample("O-E");
        String purchaseRequestId = acquisitionRequestId(example);
        mockGateway.armAcquisitionFault(purchaseRequestId, "DELAY_RESPONSE", 3_000);
        nextDay();
        submit(DAY);
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:UNKNOWN");
        cancelItem(example, "B");
        cancelItem(example, "A");
        pay("O-M", 100_000);
        LedgerSnapshot before = snapshot();
        nextDay();

        postJob("SUBMIT_ACQUISITION", NEXT_DAY, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.deferred").value(2))
                .andExpect(jsonPath("$.counts.netted").value(0));
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED");
        assertThat(jdbcTemplate.queryForList("SELECT CONCAT(request_id, ':', submit_count) FROM acquisition_request"
                + " WHERE kind = 'PURCHASE' AND amount = 65000", String.class))
                .containsExactly(purchaseRequestId + ":2");
        verify(settlementGateway, times(2)).submit(argThat(sent -> sent.requestId().equals(purchaseRequestId)));
        submit(NEXT_DAY);

        assertThat(requestRows(example)).containsExactlyInAnyOrder("PURCHASE:65000:ACCEPTED",
                "REFUND:26000:ACCEPTED", "REFUND:39000:ACCEPTED");
        importFiles(DAY);
        importFiles(NEXT_DAY);
        reconcile(DAY);
        reconcile(NEXT_DAY);
        nextDay();
        depositAndClose(DAY, NEXT_DAY);
        // D: 65,000원. D+1: 100,000 - 65,000 = 35,000원
        assertThat(balancedPayouts()).containsExactly(DAY + ":64025:975", NEXT_DAY + ":34475:525");
        assertLedgersIntact(before);
    }

    @Test
    void c15b_refundOnlyDayOpensNegativePayout() throws Exception {
        long example = paidExample("O-E");
        nextDay();
        daily(DAY);
        cancelItem(example, "B");
        LedgerSnapshot before = snapshot();
        nextDay();

        daily(NEXT_DAY);

        assertThat(requestRows(example))
                .containsExactly("PURCHASE:65000:ACCEPTED", "REFUND:26000:ACCEPTED");
        String refundGroup = "PAYOUT:" + payoutRef(NEXT_DAY);
        nextDay();
        depositPayoutsOfA(DAY);
        reconcile(DAY);
        reconcile(NEXT_DAY);
        assertThat(unresolvedOfAllStages())
                .extracting(item -> item.get("issueType").asString(), item -> item.get("status").asString())
                .containsExactly(tuple("NEGATIVE_PAYOUT", "OPEN"));
        assertThat(issueRow("NEGATIVE_PAYOUT").get("source_ref")).isEqualTo(refundGroup);
        close(DAY);
        assertThat(providersOfItems(DAY, 1)).containsExactly("A");
        JsonNode candidate = query("/closes/candidates?businessDate=" + NEXT_DAY).get("candidates").get(0);
        assertThat(candidate.get("included").asBoolean()).isFalse();
        assertThat(candidate.get("exclusionReason").asString()).isEqualTo("OPEN_ISSUE");
        close(NEXT_DAY);
        assertThat(count("SELECT COUNT(*) FROM settlement_run WHERE business_date = ?", NEXT_DAY)).isZero();
        assertLedgersIntact(before);
    }

    private String acquisitionRequestId(long paymentId) {
        return "ACQ-" + entryId(paymentId, "AUTHORIZE");
    }

    private long payComposite(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        return paymentService.pay(composite(orderRef)).view().paymentId();
    }

    private static PayCommand composite(String orderRef) {
        return new PayCommand(TestCallers.MEMBER, "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))),
                "mock-approve");
    }
}
