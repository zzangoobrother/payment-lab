package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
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
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정산 인수 테스트(T09와 PDF 예시, Phase 4a·4b 설계 6장). 정산 작업과 파일 업로드는 운영 API로만 실행하고
 * 결과는 DB 행과 이슈 조회 API로 확인한다. 영업일마다의 순서는 4b 설계 5.1(청구 → 거래 내역 → 지급 예정 →
 * 매입 결과 → 대사)이다.
 */
@AutoConfigureMockMvc
class SettlementAcceptanceTest extends RecoveryScenarios {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-acceptance";
    private static final String REASON = "인수 테스트";
    private static final long MEMBER_ID = 1L;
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
        cancelService.cancel(new CancelCommand("C-" + paymentId, paymentId));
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
        paymentService.pay(new PayCommand("PAY-O-P", "O-P", Channel.ONLINE,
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

    private String acquisitionRequestId(long paymentId) {
        return "ACQ-" + entryId(paymentId, "AUTHORIZE");
    }

    private long payComposite(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        return paymentService.pay(composite(orderRef)).view().paymentId();
    }

    private static PayCommand composite(String orderRef) {
        return new PayCommand("PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))),
                "mock-approve");
    }
}
