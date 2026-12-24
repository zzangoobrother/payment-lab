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
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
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
 * Phase 4a 인수 테스트(T09의 승인·매입 부분, 설계 6장). 정산 작업과 파일 업로드는 운영 API로만 실행하고
 * 결과는 DB 행과 이슈 조회 API로 확인한다. 영업일마다의 순서는 설계 5.1(청구 → 거래 내역 → 매입 결과 → 대사)이다.
 */
@AutoConfigureMockMvc
class SettlementAcceptanceTest extends RecoveryScenarios {

    private static final String BASE = "/v1/ops/settlement";
    private static final String OPERATOR = "op-acceptance";
    private static final String REASON = "인수 테스트";
    private static final String OWNER = "settlement-acceptance-worker";
    private static final long MEMBER_ID = 1L;
    /** 설정된 결제사 전부. B는 거래가 없어도 빈 파일을 적재해야 파일 미도착이 남지 않는다. */
    private static final List<String> PROVIDERS = List.of("A", "B");
    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;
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

    /** ② 거래 내역과 ③ 매입 결과. */
    private void importFiles(LocalDate businessDate) throws Exception {
        for (String provider : PROVIDERS) {
            runJob("IMPORT_TRANSACTIONS", businessDate, provider);
            runJob("IMPORT_ACQUISITIONS", businessDate, provider);
        }
    }

    /** ④ 대사. */
    private void reconcile(LocalDate businessDate) throws Exception {
        runJob("RECONCILE", businessDate, null);
    }

    /** 영업일이 끝난 뒤의 하루 흐름 ①~④. */
    private void daily(LocalDate businessDate) throws Exception {
        submit(businessDate);
        importFiles(businessDate);
        reconcile(businessDate);
    }

    /** 이슈 조회 API에서 아직 풀리지 않은(WAITING·OPEN) 이슈. */
    private List<JsonNode> unresolved() throws Exception {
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

    private String merchantRequestId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.merchant_request_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", String.class, paymentId);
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
        Map<String, Object> waiting = issueRow("NOT_ACQUIRED");
        assertThat(waiting.get("source_ref")).isEqualTo("ENTRY:" + entryId);

        nextDay();
        daily(NEXT_DAY);

        assertUnresolved(tuple("NOT_ACQUIRED", "OPEN"));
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
        assertLedgersIntact(before);
    }

    @Test
    void t09e_omittedTransactionRowIsExternalMissing() throws Exception {
        PdfExample example = pdfExample();
        String omitted = merchantRequestId(example.first());
        LedgerSnapshot before = snapshot();
        nextDay();
        submit(DAY);
        // A의 거래 내역은 내려받지 않고, 승인 한 행을 뺀 파일을 올린다
        upload("TRANSACTIONS", "A", DAY, CsvTamper.of(mockGateway.settlementFile("transactions", DAY))
                .removeRow(row -> row.get(2).equals(omitted)).build());
        runJob("IMPORT_TRANSACTIONS", DAY, "B");
        for (String provider : PROVIDERS) {
            runJob("IMPORT_ACQUISITIONS", DAY, provider);
        }

        reconcile(DAY);

        assertUnresolved(tuple("EXTERNAL_MISSING", "OPEN"));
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

        reset(settlementGateway);
        nextDay();
        daily(NEXT_DAY);

        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(issueRow("NOT_ACQUIRED").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("ACQUISITION_LATE", "OPEN"));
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
        // D의 파일을 받은 뒤에야 요청이 Mock에 도착한다. 매입 영업일은 D다
        assertThat(settlementGateway.submit(inFlight.get()))
                .isEqualTo(new AcquisitionSubmitResult.Accepted(DAY));
        reconcile(DAY);
        assertUnresolved(tuple("NOT_ACQUIRED", "WAITING"));
        assertThat(count("SELECT COUNT(*) FROM acquisition_record")).isZero();

        nextDay();
        daily(NEXT_DAY);

        assertThat(requestStatus(paymentId, "AUTHORIZE")).isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject("SELECT business_date FROM acquisition_record", String.class))
                .isEqualTo(DAY.toString());
        assertThat(issueRow("NOT_ACQUIRED").get("status")).isEqualTo("RESOLVED");
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'ACQUISITION_LATE'"))
                .isZero();
        assertNoUnresolvedIssues();
        assertLedgersIntact(before);
    }

    @Test
    void f1_missingFileAndLostApprovalNeverShowsZeroIssues() throws Exception {
        long paymentId = payAndLoseProviderRecord("O-1");
        LedgerSnapshot before = snapshot();
        nextDay();
        doReturn(new SettlementFileResult.Unavailable("HTTP_500")).when(settlementGateway)
                .download(eq("A"), eq("transactions"), eq(DAY), anyLong());
        submit(DAY);
        postJob("IMPORT_TRANSACTIONS", DAY, "A")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SETTLEMENT_SOURCE_UNAVAILABLE"));
        runJob("IMPORT_ACQUISITIONS", DAY, "A");
        runJob("IMPORT_TRANSACTIONS", DAY, "B");
        runJob("IMPORT_ACQUISITIONS", DAY, "B");

        reconcile(DAY);

        assertUnresolved(tuple("SOURCE_FILE_MISSING", "WAITING"));
        assertThat(issueRow("SOURCE_FILE_MISSING").get("source_ref"))
                .isEqualTo("FILE:TRANSACTIONS:A:" + DAY);

        nextDay();
        reconcile(DAY);

        assertUnresolved(tuple("SOURCE_FILE_MISSING", "OPEN"));

        reset(settlementGateway);
        runJob("IMPORT_TRANSACTIONS", DAY, "A");
        // 파일을 적재했지만 대사 전이라 이슈는 그대로 남아 있다
        assertUnresolved(tuple("SOURCE_FILE_MISSING", "OPEN"));
        reconcile(DAY);

        assertThat(issueRow("SOURCE_FILE_MISSING").get("status")).isEqualTo("RESOLVED");
        assertUnresolved(tuple("INTERNAL_MISSING", "OPEN"));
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
        assertLedgersIntact(before);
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

    /** 카드 승인 직후 포인트 예약을 SQL로 일관되게 해제해 보상 취소를 일으키고 작업자로 끝낸다. */
    private long compensatedPayment(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED'"
                    + " WHERE member_id = ? AND status = 'HELD'", MEMBER_ID);
            jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 20000 WHERE member_id = ?",
                    MEMBER_ID);
            jdbcTemplate.update("UPDATE point_lot SET reserved = 0 WHERE member_id = ?", MEMBER_ID);
            return result;
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(composite(orderRef)).view().paymentId();
        reset(gateway);
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        return paymentId;
    }

    /**
     * 설계 6장 A-1의 상태. 결제사는 승인했지만 응답이 유실되고, 조회 시점에만 Mock의 승인 기록이 없어
     * 내부는 NOT_SENT로 확정한다.
     */
    private long payAndLoseProviderRecord(String orderRef) throws SQLException {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("응답 유실");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, AMOUNT, "mock-approve"))
                .view().paymentId();
        reset(gateway);
        String requestId = merchantRequestId(paymentId);
        // 승인 유효 기한(5분)이 지나야 기록 없음이 확정 미처리가 된다
        testTime.advance(Duration.ofMinutes(6));
        try (Connection connection = mockDbConnection("mockpg")) {
            execute(connection, "CREATE TEMPORARY TABLE lost_record AS"
                    + " SELECT * FROM mock_authorization WHERE request_id = ?", requestId);
            execute(connection, "DELETE FROM mock_authorization WHERE request_id = ?", requestId);
            worker.runOnce(OWNER);
            // 조회에 답하며 남긴 확정 미처리 기록을 지우고 원래 승인 기록을 되돌린다
            execute(connection, "DELETE FROM mock_authorization WHERE request_id = ?", requestId);
            execute(connection, "INSERT INTO mock_authorization SELECT * FROM lost_record");
        }
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        return paymentId;
    }

    private static void execute(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }
}
