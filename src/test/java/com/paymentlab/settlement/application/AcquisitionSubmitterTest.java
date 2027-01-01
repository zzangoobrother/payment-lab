package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.application.AcquisitionSubmitter.Delivery;
import com.paymentlab.settlement.application.AcquisitionSubmitter.Submission;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestGatewayFaults;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 매입 청구 전송(설계 5.6 2단계)을 실제 MySQL과 Mock 결제사로 검증한다. */
class AcquisitionSubmitterTest extends PartialCancelScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** 기본 read timeout(2초)보다 긴 Mock 응답 지연. */
    private static final long LOST_RESPONSE_MILLIS = 3_000;

    @Autowired
    SubmitAcquisitionJob job;
    @Autowired
    AcquisitionSubmitter submitter;
    @Autowired
    AcquisitionRequestCreator creator;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    AcquisitionRequestRepository requests;
    @Autowired
    CancelService cancelService;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SettlementGateway settlementGateway;

    private Map<String, Long> submit(String provider) {
        return job.run(DAY, provider, "ops", "테스트").counts();
    }

    private static Map<String, Long> counts(long created, long netted, long deferred, long accepted, long rejected,
            long unknown) {
        return Map.of("created", created, "netted", netted, "deferred", deferred, "accepted", accepted,
                "rejected", rejected, "unknown", unknown);
    }

    private void createRequests() {
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트"),
                run -> creator.create("A", DAY, run));
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-" + paymentId, paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
    }

    private long entryId(long paymentId, String action) {
        return count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = ? AND e.attempt_id IS NOT NULL""", paymentId, action);
    }

    private AcquisitionRequest requestOf(long paymentId, String action) {
        return requests.findByPaymentEntryId(entryId(paymentId, action)).orElseThrow();
    }

    private void loseResponseOf(long paymentId, String action) {
        mockGateway.armAcquisitionFault("ACQ-" + entryId(paymentId, action), "DELAY_RESPONSE", LOST_RESPONSE_MILLIS);
    }

    private List<String> mockAcquisitionKinds() throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(
                        "SELECT kind FROM mock_acquisition WHERE status = 'ACCEPTED' ORDER BY kind")) {
            return readRows(rs).stream().map(row -> (String) row.get("kind")).toList();
        }
    }

    @Test
    void responseLossBecomesUnknownThenAcceptedOnResend() {
        long paymentId = paidPayment("O-1");
        createRequests();
        loseResponseOf(paymentId, "AUTHORIZE");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(0, 0, 0, 0, 0, 1));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.UNKNOWN);

        assertThat(submit("A")).isEqualTo(counts(0, 0, 0, 1, 0, 0));

        AcquisitionRequest request = requestOf(paymentId, "AUTHORIZE");
        assertThat(request.status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(request.submitCount()).isEqualTo(2);
        assertThat(mockGateway.stats().acquisitionCalls()).isEqualTo(2);
        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isEqualTo(1);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void crashBeforeSendLeavesCreatedAndResendIsAccepted() {
        long paymentId = paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        doThrow(new IllegalStateException("전송 전 중단")).when(hooks).afterSubmitCommitted(anyLong());

        assertThatThrownBy(() -> submit("A")).hasMessage("전송 전 중단");

        AcquisitionRequest left = requestOf(paymentId, "AUTHORIZE");
        assertThat(left.status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(left.submitCount()).isEqualTo(1);
        assertThat(mockGateway.stats().acquisitionCalls()).isZero();

        doNothing().when(hooks).afterSubmitCommitted(anyLong());
        assertThat(submit("A")).isEqualTo(counts(0, 0, 0, 1, 0, 0));

        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(requestOf(paymentId, "AUTHORIZE").submitCount()).isEqualTo(2);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void neverSubmittedPurchaseIsNettedWhenCanceledAndSoIsItsRefund() {
        long paymentId = paidPayment("O-1");
        createRequests();
        cancel(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(0, 1, 1, 0, 0, 0));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(requestOf(paymentId, "AUTHORIZE").submitCount()).isZero();

        assertThat(submit("A")).isEqualTo(counts(0, 1, 0, 0, 0, 0));
        assertThat(requestOf(paymentId, "CANCEL").status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(mockGateway.stats().acquisitionCalls()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void neverSubmittedPurchaseIsSentInFullAfterPartialCancel() throws SQLException {
        long paymentId = paidItems("O-1", 0, 0, item("A", 60_000, 0), item("B", 40_000, 0));
        createRequests();
        cancelItem(paymentId, "B");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(0, 0, 1, 1, 0, 0));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(requestOf(paymentId, "AUTHORIZE").amount()).isEqualTo(Money.won(100_000));

        assertThat(submit("A")).isEqualTo(counts(1, 0, 0, 1, 0, 0));
        assertThat(requestOf(paymentId, "CANCEL").amount()).isEqualTo(Money.won(40_000));
        assertThat(mockAcquisitionKinds()).containsExactly("PURCHASE", "REFUND");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void neverSubmittedPurchaseIsNettedOnceItemsAreAllCanceled() {
        long paymentId = paidItems("O-1", 0, 0, item("A", 60_000, 0), item("B", 40_000, 0));
        createRequests();
        cancelItem(paymentId, "B");
        cancelItem(paymentId, "A");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");

        assertThat(submit("A")).isEqualTo(counts(0, 1, 2, 0, 0, 0));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(submit("A")).isEqualTo(counts(0, 2, 0, 0, 0, 0));
        assertThat(mockGateway.stats().acquisitionCalls()).isZero();
    }

    private void cancelItem(long paymentId, String itemRef) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-" + paymentId + "-" + itemRef,
                paymentId, List.of(itemRef)));
    }

    @Test
    void unknownPurchaseIsResentNotNettedAfterCancel() {
        long paymentId = paidPayment("O-1");
        createRequests();
        loseResponseOf(paymentId, "AUTHORIZE");
        submit("A");
        cancel(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(0, 0, 1, 1, 0, 0));

        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(mockGateway.stats().acquisitionCalls()).isEqualTo(2);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void sentButUnrecordedPurchaseIsNotNettedAfterCancel() throws SQLException {
        long paymentId = paidPayment("O-1");
        doThrow(new IllegalStateException("반영 전 중단")).when(hooks).afterSubmitResponse(anyLong());
        assertThatThrownBy(() -> submit("A")).hasMessage("반영 전 중단");
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(requestOf(paymentId, "AUTHORIZE").submitCount()).isEqualTo(1);
        doNothing().when(hooks).afterSubmitResponse(anyLong());
        cancel(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(0, 0, 1, 1, 0, 0));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);

        assertThat(submit("A")).isEqualTo(counts(1, 0, 0, 1, 0, 0));
        assertThat(requestOf(paymentId, "CANCEL").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(mockAcquisitionKinds()).containsExactly("PURCHASE", "REFUND");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void cancelWinningAtMockRejectsPurchaseAndNetsRefund() {
        long paymentId = paidPayment("O-1");
        AtomicReference<LedgerSnapshot> afterCancel = new AtomicReference<>();
        // 전송 직전(TX-A 커밋 뒤)에 취소가 먼저 결제사에 닿는다
        doAnswer(invocation -> {
            cancel(paymentId);
            afterCancel.set(LedgerSnapshot.take(jdbcTemplate));
            return null;
        }).when(hooks).afterSubmitCommitted(anyLong());

        assertThat(submit("A")).isEqualTo(counts(1, 0, 0, 0, 1, 0));

        AcquisitionRequest purchase = requestOf(paymentId, "AUTHORIZE");
        assertThat(purchase.status()).isEqualTo(AcquisitionRequestStatus.REJECTED);
        assertThat(purchase.rejectCode()).isEqualTo("ALREADY_CANCELED");

        assertThat(submit("A")).isEqualTo(counts(0, 1, 0, 0, 0, 0));
        assertThat(requestOf(paymentId, "CANCEL").status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(afterCancel.get());
    }

    @Test
    void requestsGoOnlyToTheProviderOfTheOriginalAuthorization() {
        paidPayment("O-A");
        testOrders.create("O-B", Channel.ONLINE, 50_000);
        long onB = paymentService.pay(new PayCommand(TestCallers.MEMBER, "PAY-O-B", "O-B", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(50_000))), "mock-approve", "PREMIUM"))
                .view().paymentId();
        assertThat(paymentStatus(onB)).isEqualTo("PAID");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(1, 0, 0, 1, 0, 0));

        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isEqualTo(1);
        assertThat(mockGatewayB.stats().acquisitionCalls()).isZero();
        assertThat(requests.findByPaymentEntryId(entryId(onB, "AUTHORIZE"))).isEmpty();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void lateUnknownResultDoesNotOverwriteAccepted() {
        long paymentId = paidPayment("O-1");
        createRequests();
        loseResponseOf(paymentId, "AUTHORIZE");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<Map<String, Long>> later = new AtomicReference<>();
        // 첫 실행이 결과를 반영하기 전에 lease가 지나고 다음 실행이 청구를 확정한다
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                testTime.advance(Duration.ofMinutes(11));
                later.set(submit("A"));
            }
            return null;
        }).when(hooks).afterSubmitResponse(anyLong());

        assertThatThrownBy(() -> submit("A")).isInstanceOf(RunLostException.class);

        assertThat(later.get()).isEqualTo(counts(0, 0, 0, 1, 0, 0));
        assertThat(requestOf(paymentId, "AUTHORIZE").status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run WHERE status = 'ABANDONED'")).isEqualTo(1);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void finalStateIsNeitherOverwrittenNorCounted() {
        long paymentId = paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        // 결과를 반영하기 전에 청구가 이미 최종 상태가 되었다
        doAnswer(invocation -> {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> requests
                    .findByIdForUpdate(invocation.getArgument(0)).orElseThrow()
                    .applyResult(AcquisitionRequestStatus.REJECTED, "LIMIT", testTime.now()));
            return null;
        }).when(hooks).afterSubmitResponse(anyLong());

        assertThat(submit("A")).isEqualTo(counts(1, 0, 0, 0, 0, 0));

        AcquisitionRequest request = requestOf(paymentId, "AUTHORIZE");
        assertThat(request.status()).isEqualTo(AcquisitionRequestStatus.REJECTED);
        // 최종 상태의 청구는 보내지 않고 그 상태를 돌려준다
        AtomicReference<AcquisitionRequestStatus> returned = new AtomicReference<>();
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트"),
                run -> returned.set(submitter.submitOne(request.id(), run).status()));
        assertThat(returned.get()).isEqualTo(AcquisitionRequestStatus.REJECTED);
        assertThat(mockGateway.stats().acquisitionCalls()).isEqualTo(1);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void submitOneReportsDelivery() {
        long confirmed = paidPayment("O-1");
        long accepted = paidPayment("O-2");
        long garbled = paidPayment("O-3");
        long unreachable = paidPayment("O-4");
        createRequests();
        jdbcTemplate.update("UPDATE acquisition_request SET status = 'ACCEPTED' WHERE id = ?",
                requestOf(confirmed, "AUTHORIZE").id());
        TestGatewayFaults.garbles(settlementGateway, matches(requestOf(garbled, "AUTHORIZE")));
        TestGatewayFaults.neverReaches(settlementGateway, matches(requestOf(unreachable, "AUTHORIZE")));

        assertThat(submitOne(confirmed)).isEqualTo(
                new Submission(AcquisitionRequestStatus.ACCEPTED, Delivery.NOT_SENT));
        assertThat(submitOne(accepted)).isEqualTo(
                new Submission(AcquisitionRequestStatus.ACCEPTED, Delivery.RESPONDED));
        assertThat(submitOne(garbled)).isEqualTo(
                new Submission(AcquisitionRequestStatus.UNKNOWN, Delivery.RESPONDED));
        assertThat(submitOne(unreachable)).isEqualTo(
                new Submission(AcquisitionRequestStatus.UNKNOWN, Delivery.NO_RESPONSE));
        // 해석 불가는 실제로 보낸 것이고, 닿지 않은 것은 결제사에 없다
        assertThat(mockGateway.stats().acquisitionAcceptedCount()).isEqualTo(2);
    }

    private static Predicate<AcquisitionSubmission> matches(AcquisitionRequest request) {
        String requestId = request.requestId();
        return submission -> submission.requestId().equals(requestId);
    }

    private Submission submitOne(long paymentId) {
        long rowId = requestOf(paymentId, "AUTHORIZE").id();
        AtomicReference<Submission> returned = new AtomicReference<>();
        runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트"),
                run -> returned.set(submitter.submitOne(rowId, run)));
        return returned.get();
    }

    @Test
    void submissionDoesNotTouchProviderCircuits() {
        // 같은 requestId를 다른 금액으로 먼저 보내 두면 이후의 전송은 409(요청 ID 충돌)가 된다
        for (int i = 0; i < 12; i++) {
            long paymentId = paidPayment("O-" + i);
            mockGateway.submitAcquisition("ACQ-" + entryId(paymentId, "AUTHORIZE"), "PURCHASE",
                    authorizationExtTxId(paymentId), null, AMOUNT + 1, "M001", DAY);
        }
        providerCircuits.resetAll();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(submit("A")).isEqualTo(counts(12, 0, 0, 0, 12, 0));

        assertThat(jdbcTemplate.queryForList(
                "SELECT DISTINCT CONCAT(status, ':', reject_code) FROM acquisition_request", String.class))
                .containsExactly("REJECTED:REQUEST_ID_CONFLICT");
        var circuit = providerCircuits.circuitBreaker("A");
        assertThat(circuit.getState().name()).isEqualTo("CLOSED");
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }
}
