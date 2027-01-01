package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.settlement.infrastructure.CardLedgerReader;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.TestCallers;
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
class AcquisitionRequestCreatorTest extends PartialCancelScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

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
    PlatformTransactionManager transactionManager;

    private Map<String, Long> create(String provider, LocalDate businessDate) {
        return runner.run(new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, provider, "ops", "테스트"),
                run -> creator.create(provider, businessDate, run)).counts();
    }

    private static Map<String, Long> counts(long created, long netted, long deferred) {
        return Map.of("created", created, "netted", netted, "deferred", deferred);
    }

    private void cancel(long paymentId) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-" + paymentId, paymentId));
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
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER,
                "PAY-" + orderRef, orderRef, Channel.ONLINE, legs,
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
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofDays(30)));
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

    @Test
    void partiallyCanceledPurchaseIsClaimedAtTheAuthorizedAmount() {
        long paymentId = paidItems("O-1", 0, 0, item("A", 60_000, 0), item("B", 40_000, 0));
        cancelItem(paymentId, "B");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThat(create("A", DAY)).isEqualTo(counts(1, 0, 1));

        AcquisitionRequest purchase = requestOf(entryId(paymentId, "AUTHORIZE"));
        assertThat(purchase.status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(purchase.amount()).isEqualTo(Money.won(100_000));
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void fullCancelWithoutCancelRecordStillNetsThePurchase() {
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofDays(30)));
        long compensated = compensatedPayment("O-X");
        long beforeV15 = paidPayment("O-1");
        cancel(beforeV15);
        // V15 이전의 취소는 원장에 취소 건이 없다
        jdbcTemplate.update("UPDATE payment_entry SET cancel_id = NULL WHERE action = 'CANCEL'");
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL' AND cancel_id IS NULL"))
                .isEqualTo(2);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 4, 0));

        assertThat(requestOf(entryId(compensated, "AUTHORIZE")).status())
                .isEqualTo(AcquisitionRequestStatus.NETTED);
        assertThat(requestOf(entryId(beforeV15, "AUTHORIZE")).status())
                .isEqualTo(AcquisitionRequestStatus.NETTED);
    }

    @Test
    void legIsFullyCanceledOnlyWhenCancelEntriesSumToTheAuthorization() {
        long paymentId = paidItems("O-1", 0, 0, item("A", 60_000, 0), item("B", 40_000, 0));
        long other = paidPayment("O-2");
        long legId = cardLegId(paymentId);
        List<Long> legIds = List.of(legId, cardLegId(other));

        cancelItem(paymentId, "B");

        assertThat(ledger.findFullCancels(legIds)).isEmpty();
        assertThat(ledger.isFullyCanceled(legId)).isFalse();

        cancelItem(paymentId, "A");

        long last = count("SELECT MAX(id) FROM payment_entry WHERE leg_id = ? AND action = 'CANCEL'", legId);
        assertThat(ledger.findFullCancels(legIds)).containsExactly(Map.entry(legId, last));
        assertThat(ledger.isFullyCanceled(legId)).isTrue();
    }

    private long cardLegId(long paymentId) {
        return count("SELECT id FROM payment_leg WHERE payment_id = ? AND method = 'CARD'", paymentId);
    }

    private void cancelItem(long paymentId, String itemRef) {
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "CANCEL-" + paymentId + "-" + itemRef,
                paymentId, List.of(itemRef)));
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
