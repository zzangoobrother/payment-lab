package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.settlement.infrastructure.CardLedgerReader;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 카드 원장에서 매입 청구를 만드는 1단계(설계 5.6)를 실제 결제·취소 흐름의 원장으로 검증한다. */
class AcquisitionRequestCreatorTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;

    @Autowired
    AcquisitionRequestCreator creator;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    AcquisitionRequestRepository requests;
    @Autowired
    CardLedgerReader ledger;
    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker recoveryWorker;
    @Autowired
    PlatformTransactionManager transactionManager;

    private Map<String, Long> create(String provider, LocalDate businessDate) {
        return runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, provider, "ops", "테스트"),
                run -> creator.create(provider, businessDate, run)).counts();
    }

    private static Map<String, Long> counts(long created, long netted, long deferred) {
        return Map.of("created", created, "netted", netted, "deferred", deferred);
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand("CANCEL-" + paymentId, paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
    }

    private long pay(String orderRef, String cardGroup, long card, long point) {
        testOrders.create(orderRef, Channel.ONLINE, card + point);
        List<LegSpec> legs = new ArrayList<>();
        if (card > 0) {
            legs.add(new LegSpec(PaymentMethod.CARD, Money.won(card)));
        }
        if (point > 0) {
            testPoints.earn(MEMBER_ID, point, testTime.now().plus(Duration.ofDays(30)));
            legs.add(new LegSpec(PaymentMethod.POINT, Money.won(point)));
        }
        long paymentId = paymentService.pay(new PayCommand("PAY-" + orderRef, orderRef, Channel.ONLINE, legs,
                card > 0 ? "mock-approve" : null, cardGroup)).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    /** 결제의 카드 원장 ID. */
    private long entryId(long paymentId, String action) {
        return count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = ? AND e.attempt_id IS NOT NULL""", paymentId, action);
    }

    private AcquisitionRequest requestOf(long entryId) {
        return requests.findByPaymentEntryId(entryId).orElseThrow();
    }

    private long requestCount() {
        return count("SELECT COUNT(*) FROM acquisition_request");
    }

    private void change(long entryId, Consumer<AcquisitionRequest> change) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                change.accept(requests.findByIdForUpdate(requestOf(entryId).id()).orElseThrow()));
    }

    /** 청구를 한 번 전송한 것으로 만들고 결과를 반영한다. */
    private void submit(long entryId, AcquisitionRequestStatus result) {
        change(entryId, request -> {
            request.markSubmitting(testTime.now());
            request.applyResult(result, result == AcquisitionRequestStatus.REJECTED ? "LIMIT" : null,
                    testTime.now());
        });
    }

    @Test
    void authorizationBecomesPurchaseCreated() {
        long paymentId = paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(1, 0, 0));

        long entryId = entryId(paymentId, "AUTHORIZE");
        AcquisitionRequest request = requestOf(entryId);
        assertThat(request.requestId()).isEqualTo("ACQ-" + entryId);
        assertThat(request.kind().name()).isEqualTo("PURCHASE");
        assertThat(request.status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(request.provider()).isEqualTo("A");
        assertThat(request.merchantId()).isEqualTo("M001");
        assertThat(request.amount()).isEqualTo(Money.won(AMOUNT));
        assertThat(request.businessDate()).isEqualTo(DAY);
        assertThat(request.submitCount()).isZero();
        assertThat(request.submittedAt()).isNull();
        assertThat(request.createdAt()).isEqualTo(testTime.now());
        assertThat(request.updatedAt()).isEqualTo(testTime.now());
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void authorizationWithCancelEntryIsNettedTogetherWithItsRefund() {
        long paymentId = paidPayment("O-1");
        cancel(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 2, 0));

        AcquisitionRequest purchase = requestOf(entryId(paymentId, "AUTHORIZE"));
        AcquisitionRequest refund = requestOf(entryId(paymentId, "CANCEL"));
        assertThat(purchase.kind().name()).isEqualTo("PURCHASE");
        assertThat(purchase.status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(refund.kind().name()).isEqualTo("REFUND");
        assertThat(refund.status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(refund.requestId()).isEqualTo("ACQ-" + entryId(paymentId, "CANCEL"));
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void cancelAfterAcceptedPurchaseBecomesRefundCreated() {
        long paymentId = paidPayment("O-1");
        create("A", DAY);
        long authorizeEntry = entryId(paymentId, "AUTHORIZE");
        submit(authorizeEntry, AcquisitionRequestStatus.ACCEPTED);
        cancel(paymentId);
        long cancelEntry = entryId(paymentId, "CANCEL");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        // 취소 원장은 자기 시도의 거래 ID와 승인 시도의 거래 ID를 함께 들고 온다
        CardEntry entry = ledger.findEntry(cancelEntry).orElseThrow();
        assertThat(entry.action()).isEqualTo("CANCEL");
        assertThat(entry.paymentId()).isEqualTo(paymentId);
        assertThat(entry.amount()).isEqualTo(Money.won(AMOUNT));
        assertThat(entry.provider()).isEqualTo("A");
        assertThat(entry.authorizationExtTxId()).isEqualTo(authorizationExtTxId(paymentId));
        assertThat(entry.extTxId()).isNotNull().isNotEqualTo(entry.authorizationExtTxId());
        assertThat(entry.createdAt()).isEqualTo(testTime.now());
        assertThat(entry.attemptCreatedAt()).isEqualTo(testTime.now());
        CardEntry authorization = ledger.findEntry(authorizeEntry).orElseThrow();
        assertThat(authorization.extTxId()).isEqualTo(authorization.authorizationExtTxId());

        assertThat(create("A", DAY)).isEqualTo(counts(1, 0, 0));

        AcquisitionRequest refund = requestOf(cancelEntry);
        assertThat(refund.kind().name()).isEqualTo("REFUND");
        assertThat(refund.status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(refund.amount()).isEqualTo(Money.won(AMOUNT));
        assertThat(requestOf(authorizeEntry).status()).isEqualTo(AcquisitionRequestStatus.ACCEPTED);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void cancelIsDeferredWhilePurchaseIsCreatedOrUnknown() {
        long paymentId = paidPayment("O-1");
        create("A", DAY);
        cancel(paymentId);
        long authorizeEntry = entryId(paymentId, "AUTHORIZE");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 0, 1));
        assertThat(requestCount()).isEqualTo(1);

        submit(authorizeEntry, AcquisitionRequestStatus.UNKNOWN);
        assertThat(create("A", DAY)).isEqualTo(counts(0, 0, 1));
        assertThat(requestCount()).isEqualTo(1);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void cancelAfterRejectedPurchaseIsNetted() {
        long paymentId = paidPayment("O-1");
        create("A", DAY);
        submit(entryId(paymentId, "AUTHORIZE"), AcquisitionRequestStatus.REJECTED);
        cancel(paymentId);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 1, 0));

        AcquisitionRequest refund = requestOf(entryId(paymentId, "CANCEL"));
        assertThat(refund.kind().name()).isEqualTo("REFUND");
        assertThat(refund.status()).isEqualTo(AcquisitionRequestStatus.NETTED);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void lateCommittedEntryIsPickedByNextRunWithThatRunsBusinessDate() {
        long paymentId = paidPayment("O-1");
        long entryId = entryId(paymentId, "AUTHORIZE");
        // 원장 행을 잠시 빼 D 실행 시점에 아직 커밋되지 않은 상태를 만든다
        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM payment_entry WHERE id = ?", entryId);
        jdbcTemplate.update("DELETE FROM payment_entry WHERE id = ?", entryId);
        assertThat(create("A", DAY)).isEqualTo(counts(0, 0, 0));
        jdbcTemplate.update("INSERT INTO payment_entry (id, leg_id, attempt_id, action, amount, source_ref,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?)", row.get("id"), row.get("leg_id"),
                row.get("attempt_id"), row.get("action"), row.get("amount"), row.get("source_ref"),
                row.get("created_at"));
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY.plusDays(1))).isEqualTo(counts(1, 0, 0));

        assertThat(requestOf(entryId).businessDate()).isEqualTo(DAY.plusDays(1));
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void entriesFromBusinessDateEndAreLeftForLaterRuns() {
        // 영업일 D의 끝(Asia/Seoul 자정)에 정확히 생긴 원장은 D에 속하지 않는다
        testTime.set(DAY.plusDays(1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant());
        paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 0, 0));
        assertThat(requestCount()).isZero();
        assertThat(create("A", DAY.plusDays(1))).isEqualTo(counts(1, 0, 0));
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void pointEntriesAndOtherProvidersAreIgnored() {
        long pointOnly = pay("O-P", null, 0, 8_000);
        cancel(pointOnly);
        long composite = pay("O-C", null, 60_000, 20_000);
        cancel(composite);
        long onB = pay("O-B", "PREMIUM", 50_000, 0);
        long compensated = compensatedPayment("O-X");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        // 복합결제의 카드 원장 2건은 매입 전 취소, 보상 취소 건의 2건도 같다
        assertThat(create("A", DAY)).isEqualTo(counts(0, 4, 0));

        assertThat(jdbcTemplate.queryForList("SELECT payment_entry_id FROM acquisition_request", Long.class))
                .containsExactlyInAnyOrder(entryId(composite, "AUTHORIZE"), entryId(composite, "CANCEL"),
                        entryId(compensated, "AUTHORIZE"), entryId(compensated, "CANCEL"));
        assertThat(requestOf(entryId(composite, "AUTHORIZE")).amount()).isEqualTo(Money.won(60_000));

        assertThat(create("B", DAY)).isEqualTo(counts(1, 0, 0));
        AcquisitionRequest b = requestOf(entryId(onB, "AUTHORIZE"));
        assertThat(b.provider()).isEqualTo("B");
        assertThat(b.amount()).isEqualTo(Money.won(50_000));
        assertThat(requestCount()).isEqualTo(5);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    /** 카드 승인 직후 포인트 예약을 SQL로 일관되게 해제해 보상 취소를 일으키고 작업자로 끝낸다. */
    private long compensatedPayment(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofDays(30)));
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED'"
                    + " WHERE member_id = ? AND status = 'HELD'", MEMBER_ID);
            jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 20000 WHERE member_id = ?",
                    MEMBER_ID);
            jdbcTemplate.update("UPDATE point_lot SET reserved = 0 WHERE member_id = ?", MEMBER_ID);
            return result;
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(new PayCommand("PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))),
                "mock-approve")).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("RECOVERING");
        assertThat(recoveryWorker.runOnce("worker-a")).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        return paymentId;
    }

    @Test
    void rerunCreatesNothingNew() {
        paidPayment("O-1");
        cancel(paidPayment("O-2"));
        create("A", DAY);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM acquisition_request ORDER BY id");
        testTime.advance(Duration.ofMinutes(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 0, 0));

        assertThat(jdbcTemplate.queryForList("SELECT * FROM acquisition_request ORDER BY id"))
                .hasSize(3).isEqualTo(rows);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void lostRunCreatesNothing() {
        paidPayment("O-1");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        JobRequest request = new JobRequest(JobType.SUBMIT_ACQUISITION, DAY, "A", "ops", "테스트");

        assertThatThrownBy(() -> runner.run(request, run -> {
            jdbcTemplate.update("UPDATE settlement_job_run SET status = 'ABANDONED' WHERE id = ?", run.runId());
            creator.create("A", DAY, run);
        })).isInstanceOf(RunLostException.class);

        assertThat(requestCount()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void repositoryFindsSubmittableRequestsUpToBusinessDate() {
        long first = paidPayment("O-1");
        long accepted = paidPayment("O-2");
        long unknown = paidPayment("O-3");
        create("A", DAY);
        submit(entryId(accepted, "AUTHORIZE"), AcquisitionRequestStatus.ACCEPTED);
        submit(entryId(unknown, "AUTHORIZE"), AcquisitionRequestStatus.UNKNOWN);
        AcquisitionRequest created = requestOf(entryId(first, "AUTHORIZE"));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(requests.findSubmittableIds("A", DAY))
                .containsExactly(created.id(), requestOf(entryId(unknown, "AUTHORIZE")).id());
        assertThat(requests.findSubmittableIds("A", DAY.minusDays(1))).isEmpty();
        assertThat(requests.findSubmittableIds("B", DAY)).isEmpty();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(requests.findByProviderAndRequestIdForUpdate("A", created.requestId()))
                    .get().extracting(AcquisitionRequest::id).isEqualTo(created.id());
            assertThat(requests.findByProviderAndRequestIdForUpdate("B", created.requestId())).isEmpty();
        });
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }
}
