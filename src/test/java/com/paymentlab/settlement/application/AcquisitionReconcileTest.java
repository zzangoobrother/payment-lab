package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.recovery.application.RecoveryWorker;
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
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 매입 대사(설계 5.7, 6장 M·Q·I-2)를 실제 결제·청구 전송·Mock 파일로 검증한다. 결제는 결제사 A로 간다. */
class AcquisitionReconcileTest extends PartialCancelScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    /** 기본 read timeout(2초)보다 긴 Mock 응답 지연. */
    private static final long LOST_RESPONSE_MILLIS = 3_000;

    /** 매입 결과 파일의 컬럼 위치. */
    private static final int EXTERNAL_ID = 0;
    private static final int REQUEST_ID = 1;
    private static final int KIND = 2;
    private static final int AMOUNT_COLUMN = 4;

    @Autowired
    ReconcileJob job;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    AcquisitionRequestCreator creator;
    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;
    @Autowired
    ReconciliationIssueRepository issues;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SettlementGateway settlementGateway;

    private void reconcile(LocalDate businessDate) {
        job.run(businessDate, "ops", "테스트");
    }

    private void submit(LocalDate businessDate) {
        submitJob.run(businessDate, "A", "ops", "테스트");
    }

    /** 전송하지 않고 청구만 만든다. */
    private void createRequests(LocalDate businessDate) {
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, "A", "ops", "테스트"),
                run -> creator.create("A", businessDate, run));
    }

    private byte[] mockFile(LocalDate date) {
        return mockGateway.settlementFile("acquisitions", date);
    }

    private void upload(LocalDate date, byte[] content) {
        upload("A", date, content);
    }

    private void upload(String provider, LocalDate date, byte[] content) {
        importJob.upload(SourceType.ACQUISITIONS, provider, date, content, "ops", "테스트");
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    /** 끝난 영업일의 빈 파일 틀을 date의 파일로 바꾼다. 시계를 옮기지 않고 결과 파일을 만들 때 쓴다. */
    private byte[] fileOf(LocalDate date, List<String>... rows) {
        CsvTamper file = CsvTamper.of(mockFile(DAY.minusDays(1))).header(set(3, date.toString()));
        for (List<String> row : rows) {
            file.addRow(row);
        }
        return file.build();
    }

    private List<String> row(String externalId, long entryId, String status, LocalDate date) {
        boolean rejected = status.equals("REJECTED");
        return List.of(externalId, "ACQ-" + entryId, "PURCHASE", originalExtTxId(entryId), Long.toString(AMOUNT),
                status, rejected ? "TEST_REJECT" : "", testTime.now().toString(), date.toString(),
                rejected ? "" : "G-" + date);
    }

    /** 원장이 속한 Leg의 승인 시도의 외부 거래 ID. 청구 전송이 원승인 ID로 보내는 값이다. */
    private String originalExtTxId(long entryId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_entry e
                JOIN payment_entry auth ON auth.leg_id = e.leg_id AND auth.action = 'AUTHORIZE'
                JOIN payment_attempt a ON a.id = auth.attempt_id
                WHERE e.id = ?""", String.class, entryId);
    }

    private static Predicate<List<String>> rowOf(long entryId) {
        return row -> row.get(REQUEST_ID).equals("ACQ-" + entryId);
    }

    private static UnaryOperator<List<String>> set(int column, String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(column, value);
            return copy;
        };
    }

    private static List<String> fileRow(byte[] file, long entryId) {
        return new String(file, java.nio.charset.StandardCharsets.UTF_8).lines()
                .map(line -> List.of(line.split(",", -1)))
                .filter(fields -> fields.size() > REQUEST_ID && fields.get(REQUEST_ID).equals("ACQ-" + entryId))
                .findFirst().orElseThrow();
    }

    /** 매입 단위의 이슈만. 승인 대사와 파일 미도착은 이 테스트의 관심이 아니다. */
    private List<ReconciliationIssue> acquisitionIssues() {
        return issues.findAll().stream()
                .filter(issue -> issue.sourceRef().startsWith("ENTRY:") || issue.sourceRef().startsWith("ACQREC:"))
                .toList();
    }

    private List<ReconciliationIssue> issuesOf(long entryId) {
        return issues.findAll().stream()
                .filter(issue -> issue.sourceRef().equals(entryRef(entryId)))
                .toList();
    }

    private ReconciliationIssue issue(String ref, IssueType type) {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.ACQUISITION, ref, type).orElseThrow();
    }

    private static String entryRef(long entryId) {
        return SourceRef.of("ENTRY", entryId);
    }

    private long entryId(long paymentId) {
        return entryId(paymentId, "AUTHORIZE");
    }

    private long entryId(long paymentId, String action) {
        return count("SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.payment_id = ? AND e.action = ?", paymentId, action);
    }

    private String requestStatus(long entryId) {
        return jdbcTemplate.queryForObject("SELECT status FROM acquisition_request WHERE payment_entry_id = ?",
                String.class, entryId);
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + paymentId, paymentId));
    }

    private void assertLedgerUnchanged(LedgerSnapshot before) {
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    private static org.assertj.core.groups.Tuple open(IssueType type) {
        return tuple(type, IssueStatus.OPEN);
    }

    private void assertIssues(long entryId, org.assertj.core.groups.Tuple... expected) {
        assertThat(issuesOf(entryId)).extracting(ReconciliationIssue::issueType, ReconciliationIssue::status)
                .containsExactlyInAnyOrder(expected);
    }

    @Test
    void rejectFaultRaisesRejected() {
        long paymentId = paidPayment("O-1");
        long entryId = entryId(paymentId);
        mockGateway.armAcquisitionFault("ACQ-" + entryId, "REJECT", 0);
        submit(DAY);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(acquisitionIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.stage()).isEqualTo(IssueStage.ACQUISITION);
            assertThat(issue.sourceRef()).isEqualTo(entryRef(entryId));
            assertThat(issue.issueType()).isEqualTo(IssueType.ACQUISITION_REJECTED);
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.detail()).isEqualTo("RESULT_REJECTED");
            assertThat(issue.provider()).isEqualTo("A");
            assertThat(issue.paymentId()).isEqualTo(paymentId);
            assertThat(issue.businessDate()).isEqualTo(DAY);
        });
        assertLedgerUnchanged(before);
    }

    @Test
    void requestIdConflictIsRejectedAndItsResultIsUnexpected() {
        long paymentA = paidPayment("O-A");
        long paymentB = paidPayment("O-B");
        long entryId = entryId(paymentA);
        // 같은 금액의 다른 원승인 B가 A의 요청 ID로 먼저 접수돼 있다
        assertThat(mockGateway.submitAcquisition("ACQ-" + entryId, "PURCHASE", authorizationExtTxId(paymentB), null,
                AMOUNT, "M001", DAY)).isEqualTo(200);
        submit(DAY);
        assertThat(requestStatus(entryId)).isEqualTo("REJECTED");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, open(IssueType.ACQUISITION_REJECTED));
        assertThat(issue(entryRef(entryId), IssueType.ACQUISITION_REJECTED).detail())
                .isEqualTo("REQUEST_ID_CONFLICT");

        nextDay();
        upload(DAY, mockFile(DAY));
        reconcile(DAY);

        assertIssues(entryId, open(IssueType.ACQUISITION_REJECTED), open(IssueType.UNEXPECTED_ACQUISITION));
        assertLedgerUnchanged(before);
    }

    @Test
    void lostConflictResponseIsOriginalMismatchThenAlsoUnexpected() {
        long paymentA = paidPayment("O-A");
        long paymentB = paidPayment("O-B");
        long entryId = entryId(paymentA);
        assertThat(mockGateway.submitAcquisition("ACQ-" + entryId, "PURCHASE", authorizationExtTxId(paymentB), null,
                AMOUNT, "M001", DAY)).isEqualTo(200);
        // 요청은 Mock에 닿아 409를 받지만 앱은 그 응답을 잃는다
        AtomicReference<AcquisitionSubmitResult> lost = new AtomicReference<>();
        doAnswer(invocation -> {
            AcquisitionSubmission submission = invocation.getArgument(0);
            Object result = invocation.callRealMethod();
            if (!submission.requestId().equals("ACQ-" + entryId)) {
                return result;
            }
            lost.set((AcquisitionSubmitResult) result);
            return new AcquisitionSubmitResult.Unknown("COMMUNICATION_ERROR");
        }).when(settlementGateway).submit(any());
        submit(DAY);
        reset(settlementGateway);
        assertThat(lost.get()).isEqualTo(new AcquisitionSubmitResult.Rejected("REQUEST_ID_CONFLICT"));
        assertThat(requestStatus(entryId)).isEqualTo("UNKNOWN");
        assertThat(count("SELECT submit_count FROM acquisition_request WHERE payment_entry_id = ?", entryId))
                .isEqualTo(1);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        // 요청 ID·종류·금액·영업일이 같아도 B의 접수 결과는 원승인 ID가 A의 청구와 다르다(P-7)
        assertIssues(entryId, open(IssueType.ACQUISITION_ORIGINAL_MISMATCH));

        submit(NEXT_DAY);
        assertThat(requestStatus(entryId)).isEqualTo("REJECTED");
        reconcile(DAY);

        // 확정된 청구에 결과가 있으면 존재 여부 유형만 평가하므로 원승인 불일치는 열린 채 남는다
        assertIssues(entryId, open(IssueType.ACQUISITION_ORIGINAL_MISMATCH), open(IssueType.UNEXPECTED_ACQUISITION));
        assertLedgerUnchanged(before);
    }

    @Test
    void delayFaultWaitsThenLate() {
        long entryId = entryId(paidPayment("O-1"));
        mockGateway.armAcquisitionFault("ACQ-" + entryId, "DELAY", 1);
        submit(DAY);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(NEXT_DAY);

        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));

        nextDay();
        upload(NEXT_DAY, mockFile(NEXT_DAY));
        reconcile(NEXT_DAY);

        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.RESOLVED), open(IssueType.ACQUISITION_LATE));
        assertThat(issue(entryRef(entryId), IssueType.NOT_ACQUIRED).resolutionRef()).startsWith("ACQREC_ID:");
        assertLedgerUnchanged(before);
    }

    @Test
    void skippedSubmitDoesNotHideDelay() {
        // D에 결제하고 D의 청구 전송을 거른다
        long entryId = entryId(paidPayment("O-1"));
        nextDay();
        reconcile(DAY);
        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));
        nextDay();
        reconcile(NEXT_DAY);
        assertIssues(entryId, open(IssueType.NOT_ACQUIRED));

        submit(NEXT_DAY);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(NEXT_DAY);
        // 늦게 만든 청구가 기한을 뒤로 밀지 않는다
        assertIssues(entryId, open(IssueType.NOT_ACQUIRED));

        upload(NEXT_DAY, mockFile(NEXT_DAY));
        reconcile(NEXT_DAY);

        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.RESOLVED), open(IssueType.ACQUISITION_LATE));
        assertLedgerUnchanged(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void orphanResultsAreUnexpected() {
        long accepted = entryId(paidPayment("O-1"));
        long nettedPayment = paidPayment("O-2");
        long netted = entryId(nettedPayment);
        cancel(nettedPayment);
        submit(DAY);
        assertThat(requestStatus(netted)).isEqualTo("NETTED");
        long direct = paidPayment("O-3");
        assertThat(mockGateway.submitAcquisition("DIRECT-1", "PURCHASE", authorizationExtTxId(direct), null, AMOUNT,
                "M001", DAY)).isEqualTo(200);
        nextDay();
        byte[] file = mockFile(DAY);
        List<String> acceptedRow = fileRow(file, accepted);
        String directExternalId = new String(file, java.nio.charset.StandardCharsets.UTF_8).lines()
                .map(line -> line.split(",", -1))
                .filter(fields -> fields.length > REQUEST_ID && fields[REQUEST_ID].equals("DIRECT-1"))
                .findFirst().orElseThrow()[EXTERNAL_ID];
        upload(DAY, file);
        upload("B", DAY, CsvTamper.of(file).header(set(2, "B")).removeRow(row -> true).addRow(acceptedRow).build());
        upload(DAY, CsvTamper.of(file).removeRow(row -> true)
                .addRow(row("X-NETTED", netted, "ACQUIRED", DAY)).build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(acquisitionIssues())
                .filteredOn(issue -> issue.issueType() == IssueType.UNEXPECTED_ACQUISITION)
                .extracting(ReconciliationIssue::sourceRef, ReconciliationIssue::status,
                        ReconciliationIssue::provider, ReconciliationIssue::paymentId)
                .containsExactlyInAnyOrder(
                        tuple(SourceRef.of("ACQREC", "A", directExternalId), IssueStatus.OPEN, "A", null),
                        tuple(SourceRef.of("ACQREC", "B", acceptedRow.get(EXTERNAL_ID)), IssueStatus.OPEN, "B", null),
                        tuple(entryRef(netted), IssueStatus.OPEN, "A", nettedPayment));
        assertThat(issuesOf(accepted)).isEmpty();
        assertLedgerUnchanged(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unsentRequestWithUploadedResultStaysUnexpectedInBothOrders() {
        // (가) 적재 → 대사 → 전송 → 대사. 시계는 옮기지 않는다
        long first = entryId(paidPayment("O-1"));
        createRequests(DAY);
        upload(DAY, fileOf(DAY, row("X-1", first, "ACQUIRED", DAY)));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        submit(DAY);
        assertThat(requestStatus(first)).isEqualTo("ACCEPTED");
        reconcile(DAY);

        // (나) 적재 → 대사 없이 전송 → 대사
        assertLedgerUnchanged(before);
        long second = entryId(paidPayment("O-2"));
        createRequests(DAY);
        upload(DAY, fileOf(DAY, row("X-2", second, "ACQUIRED", DAY)));
        before = LedgerSnapshot.take(jdbcTemplate);
        submit(DAY);
        assertThat(requestStatus(second)).isEqualTo("ACCEPTED");
        reconcile(DAY);

        for (long entryId : List.of(first, second)) {
            assertIssues(entryId, open(IssueType.UNEXPECTED_ACQUISITION),
                    tuple(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));
        }
        assertLedgerUnchanged(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void duplicateArrivingAfterCleanReconcileIsDetected() {
        long entryId = entryId(paidPayment("O-1"));
        submit(DAY);
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        assertThat(acquisitionIssues()).isEmpty();

        nextDay();
        upload(NEXT_DAY, CsvTamper.of(mockFile(NEXT_DAY))
                .addRow(row("X-DUP", entryId, "ACQUIRED", NEXT_DAY)).build());
        reconcile(NEXT_DAY);

        assertIssues(entryId, open(IssueType.DUPLICATE_ACQUISITION));
        assertLedgerUnchanged(before);
    }

    @Test
    void rejectedAsAlreadyCanceledResolvesAfterCancelRecovery() {
        long paymentId = paidPayment("O-1");
        long entryId = entryId(paymentId);
        // 결제사에는 취소가 확정됐지만 앱은 응답을 받지 못해 취소 원장이 없다
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new CancelResult.Unknown("응답 유실");
        }).when(gateway).cancel(any());
        cancel(paymentId);
        reset(gateway);
        submit(DAY);
        assertThat(requestStatus(entryId)).isEqualTo("REJECTED");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, open(IssueType.ACQUISITION_REJECTED));
        assertThat(issue(entryRef(entryId), IssueType.ACQUISITION_REJECTED).detail()).isEqualTo("ALREADY_CANCELED");
        assertLedgerUnchanged(before);

        testTime.advance(Duration.ofSeconds(5));
        worker.runOnce("worker-a");
        long cancelEntryId = entryId(paymentId, "CANCEL");
        LedgerSnapshot recovered = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);

        assertIssues(entryId, tuple(IssueType.ACQUISITION_REJECTED, IssueStatus.RESOLVED));
        assertThat(issue(entryRef(entryId), IssueType.ACQUISITION_REJECTED).resolutionRef())
                .isEqualTo(SourceRef.of("ENTRY", cancelEntryId));
        assertLedgerUnchanged(recovered);
    }

    @Test
    void partiallyCanceledPurchaseRejectedAsAlreadyCanceledIsRejectedIssue() {
        long paymentId = paidItems("O-1", 0, 0, item("A", 60_000, 0), item("B", 40_000, 0));
        long entryId = entryId(paymentId);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-B-" + paymentId, paymentId,
                List.of("B")));
        // 남은 금액이 있으므로 결제사의 이 거절은 정상이 아니다
        doReturn(new AcquisitionSubmitResult.Rejected("ALREADY_CANCELED")).when(settlementGateway).submit(any());
        submit(DAY);
        reset(settlementGateway);
        assertThat(requestStatus(entryId)).isEqualTo("REJECTED");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, open(IssueType.ACQUISITION_REJECTED));
        assertThat(issue(entryRef(entryId), IssueType.ACQUISITION_REJECTED).detail()).isEqualTo("ALREADY_CANCELED");
        assertLedgerUnchanged(before);

        // 첫 전송 때 미뤄진 부분 취소의 환불은 다음 전송에서 보낼 것 없이 상계로 끝난다
        submit(DAY);
        assertThat(requestStatus(entryId(paymentId, "CANCEL"))).isEqualTo("NETTED");

        // 남은 품목까지 취소해 취소액이 매입액을 덮으면 이슈가 해소된다
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-A-" + paymentId, paymentId,
                List.of("A")));
        LedgerSnapshot canceled = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, tuple(IssueType.ACQUISITION_REJECTED, IssueStatus.RESOLVED));
        assertLedgerUnchanged(canceled);
    }

    @Test
    void amountTamperedResultRaisesOnlyAmountMismatch() {
        long entryId = entryId(paidPayment("O-1"));
        submit(DAY);
        nextDay();
        upload(DAY, CsvTamper.of(mockFile(DAY)).replace(rowOf(entryId), set(AMOUNT_COLUMN, "90000")).build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, open(IssueType.ACQUISITION_AMOUNT_MISMATCH));
        ReconciliationIssue mismatch = issue(entryRef(entryId), IssueType.ACQUISITION_AMOUNT_MISMATCH);
        assertThat(mismatch.expectedAmount()).isEqualTo(AMOUNT);
        assertThat(mismatch.actualAmount()).isEqualTo(90_000L);
        assertThat(mismatch.difference()).isEqualTo(10_000L);
        assertLedgerUnchanged(before);
    }

    @Test
    void unknownRequestWithLoadedResultHasNoIssueBeforeAndAfterResend() {
        long entryId = entryId(paidPayment("O-1"));
        mockGateway.armAcquisitionFault("ACQ-" + entryId, "DELAY_RESPONSE", LOST_RESPONSE_MILLIS);
        submit(DAY);
        assertThat(requestStatus(entryId)).isEqualTo("UNKNOWN");
        nextDay();
        upload(DAY, mockFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(acquisitionIssues()).isEmpty();
        submit(NEXT_DAY);
        assertThat(requestStatus(entryId)).isEqualTo("ACCEPTED");
        reconcile(DAY);
        assertThat(acquisitionIssues()).isEmpty();
        assertLedgerUnchanged(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void orphanIssueResolvesWhenRequestAppearsAndEntryUnitTakesOver() {
        long entryId = entryId(paidPayment("O-1"));
        upload(DAY, fileOf(DAY, row("X-EARLY", entryId, "ACQUIRED", DAY)));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        String orphanRef = SourceRef.of("ACQREC", "A", "X-EARLY");
        assertThat(issue(orphanRef, IssueType.UNEXPECTED_ACQUISITION).status()).isEqualTo(IssueStatus.OPEN);

        submit(DAY);
        reconcile(DAY);

        assertThat(issue(orphanRef, IssueType.UNEXPECTED_ACQUISITION)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.RESOLVED);
            assertThat(issue.resolutionRef()).isEqualTo(SourceRef.of("ACQREQ", "ACQ-" + entryId));
        });
        assertThat(issue(entryRef(entryId), IssueType.UNEXPECTED_ACQUISITION).status()).isEqualTo(IssueStatus.OPEN);
        assertLedgerUnchanged(before);
    }

    @Test
    void nettedPairAndAlreadyCanceledPairHaveNoIssues() {
        // Q-4: 보내기 전에 취소
        long netted = paidPayment("O-1");
        createRequests(DAY);
        cancel(netted);
        submit(DAY);
        // Q-6: 전송 기록 뒤, Mock에 닿기 전에 취소가 확정된다
        long rejected = paidPayment("O-2");
        doAnswer(invocation -> {
            cancel(rejected);
            return null;
        }).when(hooks).afterSubmitCommitted(anyLong());
        submit(DAY);
        reset(hooks);
        submit(DAY);
        assertThat(requestStatus(entryId(netted))).isEqualTo("NETTED");
        assertThat(requestStatus(entryId(netted, "CANCEL"))).isEqualTo("NETTED");
        assertThat(requestStatus(entryId(rejected))).isEqualTo("REJECTED");
        assertThat(requestStatus(entryId(rejected, "CANCEL"))).isEqualTo("NETTED");
        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isZero();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(acquisitionIssues()).isEmpty();
        assertLedgerUnchanged(before);
    }

    @Test
    void waitingNotAcquiredResolvesWithRequestRefWhenRequestIsNetted() {
        long paymentId = paidPayment("O-1");
        long entryId = entryId(paymentId);
        createRequests(DAY);
        reconcile(DAY);
        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));
        cancel(paymentId);
        submit(DAY);
        assertThat(requestStatus(entryId)).isEqualTo("NETTED");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertIssues(entryId, tuple(IssueType.NOT_ACQUIRED, IssueStatus.RESOLVED));
        assertThat(issue(entryRef(entryId), IssueType.NOT_ACQUIRED).resolutionRef())
                .isEqualTo(SourceRef.of("ACQREQ", "ACQ-" + entryId));
        assertLedgerUnchanged(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectedThenAcquiredAndReverseOrderEndTheSame() {
        long rejectedFirst = entryId(paidPayment("O-1"));
        long acquiredFirst = entryId(paidPayment("O-2"));
        submit(DAY);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        upload(DAY, fileOf(DAY, row("X-1R", rejectedFirst, "REJECTED", DAY),
                row("X-2A", acquiredFirst, "ACQUIRED", DAY)));
        reconcile(DAY);
        upload(DAY, fileOf(DAY, row("X-1A", rejectedFirst, "ACQUIRED", DAY),
                row("X-2R", acquiredFirst, "REJECTED", DAY)));
        reconcile(DAY);

        for (long entryId : List.of(rejectedFirst, acquiredFirst)) {
            assertThat(issuesOf(entryId))
                    .filteredOn(issue -> issue.status().isUnresolved())
                    .extracting(ReconciliationIssue::issueType, ReconciliationIssue::status)
                    .containsExactlyInAnyOrder(open(IssueType.ACQUISITION_REJECTED),
                            open(IssueType.DUPLICATE_ACQUISITION));
        }
        assertLedgerUnchanged(before);
    }

    @Test
    void recordsOfEarlierInterruptedFilesAreVisibleAfterLaterImport() {
        // I-2': 같은 영업일의 중단된 파일 A와, A의 행과 새 행을 담은 파일 B
        long first = entryId(paidPayment("O-1"));
        submit(DAY);
        long second = entryId(paidPayment("O-2"));
        submit(DAY);
        nextDay();
        byte[] whole = mockFile(DAY);
        interruptedUpload(DAY, CsvTamper.of(whole).removeRow(rowOf(second)).build());
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        reconcile(DAY);
        assertIssues(first, tuple(IssueType.NOT_ACQUIRED, IssueStatus.WAITING));

        upload(DAY, whole);
        reconcile(DAY);

        assertIssues(first, tuple(IssueType.NOT_ACQUIRED, IssueStatus.RESOLVED));
        assertThat(issuesOf(second)).extracting(ReconciliationIssue::status).containsOnly(IssueStatus.RESOLVED);
        assertLedgerUnchanged(before);

        // I-2'': 중단된 D+1 파일 뒤에 D+2의 파일을 적재한다
        long third = entryId(paidPayment("O-3"));
        submit(NEXT_DAY);
        nextDay();
        long fourth = entryId(paidPayment("O-4"));
        submit(NEXT_DAY.plusDays(1));
        nextDay();
        interruptedUpload(NEXT_DAY, mockFile(NEXT_DAY));
        upload(NEXT_DAY.plusDays(1), mockFile(NEXT_DAY.plusDays(1)));
        before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(NEXT_DAY.plusDays(1));

        assertThat(count("SELECT COUNT(*) FROM import_file WHERE status <> 'LOADED'")).isZero();
        assertThat(issuesOf(third)).isEmpty();
        assertThat(issuesOf(fourth)).isEmpty();
        assertLedgerUnchanged(before);
    }

    /** 첫 청크를 커밋한 뒤 중단돼 LOADING으로 남는 적재. */
    private void interruptedUpload(LocalDate date, byte[] file) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> upload(date, file)).hasMessage("중단");
        reset(hooks);
    }
}
