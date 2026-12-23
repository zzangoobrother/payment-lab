package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 승인 대사(설계 5.7, 6장 A·I-2)를 실제 결제·복구·Mock 파일로 검증한다. 결제는 시드 정책에 따라 결제사 A로 간다. */
class AuthorizationReconcileTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final String OWNER = "worker-a";

    /** 거래 내역 파일의 컬럼 위치. */
    private static final int KIND = 0;
    private static final int EXT_TX_ID = 1;
    private static final int REQUEST_ID = 2;
    private static final int ORIGINAL_EXT_TX_ID = 3;
    private static final int AMOUNT_COLUMN = 4;

    @Autowired
    ReconcileJob job;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    ReconciliationIssueRepository issues;
    @MockitoSpyBean
    SettlementHooks hooks;

    private void reconcile(LocalDate businessDate) {
        job.run(businessDate, "ops", "테스트");
    }

    private byte[] mockFile(LocalDate date) {
        return mockGateway.settlementFile("transactions", date);
    }

    private void upload(LocalDate date, byte[] content) {
        importJob.upload(SourceType.TRANSACTIONS, "A", date, content, "ops", "테스트");
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    /** 승인·취소 단위의 이슈만. 파일 미도착과 매입 이슈는 이 테스트의 관심이 아니다. */
    private List<ReconciliationIssue> authIssues() {
        return issues.findAll().stream()
                .filter(issue -> issue.sourceRef().startsWith("AUTH:") || issue.sourceRef().startsWith("CANCEL:"))
                .toList();
    }

    private ReconciliationIssue issue(String ref, IssueType type) {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.AUTHORIZATION, ref, type).orElseThrow();
    }

    private String requestId(long paymentId, String operation) {
        return jdbcTemplate.queryForObject("""
                SELECT a.merchant_request_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = ?""", String.class, paymentId, operation);
    }

    private String authRef(long paymentId) {
        return SourceRef.of("AUTH", "A", requestId(paymentId, "AUTHORIZE"));
    }

    private String cancelRef(long paymentId) {
        return SourceRef.of("CANCEL", "A", requestId(paymentId, "CANCEL"));
    }

    private long entryId(long paymentId) {
        return count("SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.payment_id = ? AND e.action = 'AUTHORIZE'", paymentId);
    }

    private long recordId(String requestId) {
        return count("SELECT MIN(id) FROM provider_transaction_record WHERE merchant_request_id = ?", requestId);
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand("C-" + paymentId, paymentId));
    }

    /** 결제사는 승인했지만 응답이 유실돼 시도가 UNKNOWN으로 남은 결제. */
    private long payWithLostResponse(String orderRef) {
        testOrders.create(orderRef, com.paymentlab.shared.Channel.ONLINE, AMOUNT);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("응답 유실");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, AMOUNT, "mock-approve"))
                .view().paymentId();
        reset(gateway);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT a.status FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", String.class, paymentId)).isEqualTo("UNKNOWN");
        return paymentId;
    }

    /** 조회 시점에만 Mock의 승인 기록이 없게 해 시도를 NOT_SENT로 확정시키고 기록을 되돌린다(2a의 기록 유실). */
    private void failByLosingProviderRecord(long paymentId) throws SQLException {
        String requestId = requestId(paymentId, "AUTHORIZE");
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
    }

    private static void execute(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }

    private static Predicate<List<String>> rowOf(String requestId) {
        return row -> row.get(REQUEST_ID).equals(requestId);
    }

    private static UnaryOperator<List<String>> set(int column, String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(column, value);
            return copy;
        };
    }

    /** 파일에서 요청 ID의 행을 찾아 외부 거래 ID만 바꾼 행. */
    private static List<String> duplicateOf(byte[] file, String requestId, String extTxId) {
        List<String> row = new String(file, java.nio.charset.StandardCharsets.UTF_8).lines()
                .map(line -> List.of(line.split(",", -1)))
                .filter(fields -> fields.size() > REQUEST_ID && fields.get(REQUEST_ID).equals(requestId))
                .findFirst().orElseThrow();
        return set(EXT_TX_ID, extTxId).apply(row);
    }

    private void assertLedgerUnchanged(LedgerSnapshot before) {
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void lostProviderRecordThenFailedInternallyIsInternalMissing() throws Exception {
        long paymentId = payWithLostResponse("O-1");
        testTime.advance(Duration.ofMinutes(6));
        failByLosingProviderRecord(paymentId);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.sourceRef()).isEqualTo(authRef(paymentId));
            assertThat(issue.stage()).isEqualTo(IssueStage.AUTHORIZATION);
            assertThat(issue.issueType()).isEqualTo(IssueType.INTERNAL_MISSING);
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.detail()).isEqualTo("NOT_SENT");
            assertThat(issue.provider()).isEqualTo("A");
            assertThat(issue.paymentId()).isEqualTo(paymentId);
            assertThat(issue.businessDate()).isEqualTo(DAY);
        });
        assertLedgerUnchanged(before);
    }

    @Test
    void unknownAttemptWaitsThenResolvesAfterRecovery() {
        long paymentId = payWithLostResponse("O-1");
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.issueType()).isEqualTo(IssueType.INTERNAL_MISSING);
            assertThat(issue.status()).isEqualTo(IssueStatus.WAITING);
            assertThat(issue.detail()).isEqualTo("UNKNOWN");
        });
        assertLedgerUnchanged(before);

        worker.runOnce(OWNER);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        LedgerSnapshot recovered = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);

        assertThat(authIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef()).isEqualTo(SourceRef.of("ENTRY", entryId(paymentId)));
        });
        assertLedgerUnchanged(recovered);
    }

    @Test
    void recoveryToNotSentUpdatesDetail() throws Exception {
        long paymentId = payWithLostResponse("O-1");
        nextDay();
        upload(DAY, mockFile(DAY));
        reconcile(DAY);
        ReconciliationIssue waiting = issue(authRef(paymentId), IssueType.INTERNAL_MISSING);
        assertThat(waiting.status()).isEqualTo(IssueStatus.WAITING);
        failByLosingProviderRecord(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        ReconciliationIssue open = issue(authRef(paymentId), IssueType.INTERNAL_MISSING);
        assertThat(open.id()).isEqualTo(waiting.id());
        assertThat(open.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(open.detail()).isEqualTo("NOT_SENT");
        assertLedgerUnchanged(before);
    }

    @Test
    void tamperedTransactionsRaiseMismatches() {
        long amount = paidPayment("O-1");
        long duplicate = paidPayment("O-2");
        long extId = paidPayment("O-3");
        long original = paidPayment("O-4");
        cancel(original);
        nextDay();
        byte[] file = mockFile(DAY);
        upload(DAY, CsvTamper.of(file)
                .replace(rowOf(requestId(amount, "AUTHORIZE")), set(AMOUNT_COLUMN, "90000"))
                .addRow(duplicateOf(file, requestId(duplicate, "AUTHORIZE"), "A-duplicate"))
                .replace(rowOf(requestId(extId, "AUTHORIZE")), set(EXT_TX_ID, "A-changed"))
                .replace(rowOf(requestId(original, "CANCEL")), set(ORIGINAL_EXT_TX_ID, "A-other"))
                .build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues())
                .extracting(ReconciliationIssue::sourceRef, ReconciliationIssue::issueType,
                        ReconciliationIssue::status, ReconciliationIssue::paymentId)
                .containsExactlyInAnyOrder(
                        tuple(authRef(amount), IssueType.AMOUNT_MISMATCH, IssueStatus.OPEN, amount),
                        tuple(authRef(duplicate), IssueType.DUPLICATE_EXTERNAL, IssueStatus.OPEN, duplicate),
                        tuple(authRef(extId), IssueType.EXTERNAL_ID_MISMATCH, IssueStatus.OPEN, extId),
                        tuple(cancelRef(original), IssueType.EXTERNAL_ID_MISMATCH, IssueStatus.OPEN, original));
        ReconciliationIssue mismatch = issue(authRef(amount), IssueType.AMOUNT_MISMATCH);
        assertThat(mismatch.expectedAmount()).isEqualTo(Money.won(AMOUNT));
        assertThat(mismatch.actualAmount()).isEqualTo(Money.won(90_000));
        assertThat(mismatch.difference()).isEqualTo(10_000L);
        assertLedgerUnchanged(before);
    }

    @Test
    void sameStringAsAuthAndCancelRequestIdAreSeparateUnits() {
        long paymentId = paidPayment("O-1");
        String requestId = requestId(paymentId, "AUTHORIZE");
        assertThat(mockGateway.cancelStatus(requestId, authorizationExtTxId(paymentId), AMOUNT, testTime.now()))
                .isEqualTo(200);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        // 같은 문자열의 승인 시도는 취소 단위의 시도가 아니다
        assertThat(authIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.sourceRef()).isEqualTo(SourceRef.of("CANCEL", "A", requestId));
            assertThat(issue.issueType()).isEqualTo(IssueType.INTERNAL_MISSING);
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.detail()).isEqualTo("NO_ATTEMPT");
            assertThat(issue.paymentId()).isNull();
        });
        assertLedgerUnchanged(before);
    }

    @Test
    void filePresenceTurnsWaitingIntoOpenOrResolved() {
        long present = paidPayment("O-1");
        long omitted = paidPayment("O-2");
        nextDay();
        byte[] file = mockFile(DAY);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues())
                .extracting(ReconciliationIssue::sourceRef, ReconciliationIssue::issueType,
                        ReconciliationIssue::status)
                .containsExactlyInAnyOrder(
                        tuple(authRef(present), IssueType.EXTERNAL_MISSING, IssueStatus.WAITING),
                        tuple(authRef(omitted), IssueType.EXTERNAL_MISSING, IssueStatus.WAITING));

        // 빈 파일도 도착한 파일이다
        upload(DAY, CsvTamper.of(file).removeRow(row -> true).build());
        reconcile(DAY);

        assertThat(authIssues()).hasSize(2).extracting(ReconciliationIssue::status).containsOnly(IssueStatus.OPEN);

        upload(DAY, CsvTamper.of(file).removeRow(rowOf(requestId(omitted, "AUTHORIZE"))).build());
        reconcile(DAY);

        assertThat(issue(authRef(present), IssueType.EXTERNAL_MISSING)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef())
                    .isEqualTo(SourceRef.of("TXREC", recordId(requestId(present, "AUTHORIZE"))));
        });
        assertThat(issue(authRef(omitted), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(authIssues()).hasSize(2);
        assertLedgerUnchanged(before);
    }

    /** D 23:59(한국 시간)에 승인되고 응답이 유실돼 D+1 00:01에 복구로 확정된 결제. */
    private long recoveredAcrossMidnight() {
        testTime.set(Instant.parse("2026-12-16T14:59:00Z"));
        long paymentId = payWithLostResponse("O-1");
        testTime.set(Instant.parse("2026-12-16T15:01:00Z"));
        worker.runOnce(OWNER);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        nextDay();
        return paymentId;
    }

    @Test
    void recoveredAcrossMidnightHasNoIssueAfterBothDays() {
        recoveredAcrossMidnight();
        upload(DAY, mockFile(DAY));
        upload(NEXT_DAY, mockFile(NEXT_DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);
        reconcile(NEXT_DAY);

        assertThat(authIssues()).isEmpty();
        assertLedgerUnchanged(before);
    }

    @Test
    void earlierFileMissingKeepsWaitingThenResolvesOrOpens() {
        long paymentId = recoveredAcrossMidnight();
        upload(NEXT_DAY, mockFile(NEXT_DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(NEXT_DAY);

        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.WAITING);

        // (나) D 파일 없이 기한 경과
        nextDay();
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);

        // 빠졌던 파일을 적재하면 해소된다
        upload(DAY, mockFile(DAY));
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.RESOLVED);

        // (가) 같은 상황에서 기한 전에 D 파일이 오면 WAITING에서 바로 해소된다
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        jdbcTemplate.update("DELETE FROM provider_transaction_record");
        jdbcTemplate.update("DELETE FROM import_file");
        testTime.advance(Duration.ofDays(-1));
        upload(NEXT_DAY, mockFile(NEXT_DAY));
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.WAITING);
        upload(DAY, mockFile(DAY));
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(authIssues()).hasSize(1);
        assertLedgerUnchanged(before);
    }

    @Test
    void omittedCancelRowIsExternalMissingOfCancelKey() {
        long paymentId = paidPayment("O-1");
        cancel(paymentId);
        nextDay();
        upload(DAY, CsvTamper.of(mockFile(DAY)).removeRow(row -> row.get(KIND).equals("CANCEL")).build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues())
                .extracting(ReconciliationIssue::sourceRef, ReconciliationIssue::issueType,
                        ReconciliationIssue::status)
                .containsExactly(tuple(cancelRef(paymentId), IssueType.EXTERNAL_MISSING, IssueStatus.OPEN));
        assertLedgerUnchanged(before);
    }

    /** 영업일 D의 대사가 끝난 뒤에 created_at이 D인 원장이 커밋된 상황. D의 거래 내역 파일에는 없다. */
    private long commitEntryOfDayLate(String orderRef) {
        Instant now = testTime.now();
        testTime.set(Instant.parse("2026-12-16T02:00:00Z"));
        long paymentId = paidPayment(orderRef);
        testTime.set(now);
        return paymentId;
    }

    @Test
    void lateCommittedEntryIsEvaluatedByNextReconcile() {
        nextDay();
        upload(DAY, mockFile(DAY));
        reconcile(DAY);

        // (가) 바로 다음 영업일 대사
        long first = commitEntryOfDayLate("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(first), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);
        assertLedgerUnchanged(before);

        // (나) 청구를 만들어 보낸 뒤의 대사
        testTime.advance(Duration.ofMinutes(1));
        long second = commitEntryOfDayLate("O-2");
        before = LedgerSnapshot.take(jdbcTemplate);
        testTime.advance(Duration.ofMinutes(1));
        submitJob.run(NEXT_DAY, "A", "ops", "테스트");
        assertThat(count("SELECT COUNT(*) FROM acquisition_request WHERE payment_entry_id = ?", entryId(second)))
                .isEqualTo(1);
        reconcile(NEXT_DAY);
        assertThat(issue(authRef(second), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);
        assertLedgerUnchanged(before);
    }

    @Test
    void approvalCreatedDirectlyAtMockIsInternalMissingWithoutPaymentId() {
        assertThat(mockGateway.authorizeStatus("R-DIRECT", 10_000, "mock-approve", testTime.now())).isEqualTo(200);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(authIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.sourceRef()).isEqualTo("AUTH:A:R-DIRECT");
            assertThat(issue.issueType()).isEqualTo(IssueType.INTERNAL_MISSING);
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.detail()).isEqualTo("NO_ATTEMPT");
            assertThat(issue.paymentId()).isNull();
        });
        assertLedgerUnchanged(before);
    }

    @Test
    void laterDuplicateKeepsOpenAmountMismatch() {
        long paymentId = paidPayment("O-1");
        String requestId = requestId(paymentId, "AUTHORIZE");
        nextDay();
        byte[] file = mockFile(DAY);
        upload(DAY, CsvTamper.of(file).replace(rowOf(requestId), set(AMOUNT_COLUMN, "90000")).build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        ReconciliationIssue mismatch = issue(authRef(paymentId), IssueType.AMOUNT_MISMATCH);
        assertThat(mismatch.status()).isEqualTo(IssueStatus.OPEN);
        testTime.advance(Duration.ofHours(1));

        upload(DAY, CsvTamper.of(file).replace(rowOf(requestId), set(EXT_TX_ID, "A-duplicate")).build());
        reconcile(DAY);

        assertThat(issue(authRef(paymentId), IssueType.DUPLICATE_EXTERNAL).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(issue(authRef(paymentId), IssueType.AMOUNT_MISMATCH)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.lastSeenAt()).isEqualTo(mismatch.lastSeenAt());
        });
        assertLedgerUnchanged(before);
    }

    @Test
    void duplicateArrivalResolvesWaitingExternalMissing() {
        long paymentId = paidPayment("O-1");
        String requestId = requestId(paymentId, "AUTHORIZE");
        nextDay();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.WAITING);
        byte[] file = mockFile(DAY);

        upload(DAY, CsvTamper.of(file).addRow(duplicateOf(file, requestId, "A-duplicate")).build());
        reconcile(DAY);

        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef()).isEqualTo(SourceRef.of("TXREC", recordId(requestId)));
        });
        assertThat(issue(authRef(paymentId), IssueType.DUPLICATE_EXTERNAL).status()).isEqualTo(IssueStatus.OPEN);
        assertThat(authIssues()).hasSize(2);
        assertLedgerUnchanged(before);
    }

    @Test
    void recordsOfInterruptedFileAreIgnoredUntilLoaded() {
        long paymentId = paidPayment("O-1");
        nextDay();
        byte[] file = mockFile(DAY);
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> upload(DAY, file)).hasMessage("중단");
        reset(hooks);
        assertThat(count("SELECT COUNT(*) FROM provider_transaction_record")).isEqualTo(1);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(issue(authRef(paymentId), IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.WAITING);

        upload(DAY, file);
        reconcile(DAY);

        assertThat(authIssues()).singleElement()
                .extracting(ReconciliationIssue::status).isEqualTo(IssueStatus.RESOLVED);
        assertLedgerUnchanged(before);
    }
}
