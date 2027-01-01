package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.ItemView;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 품목 취소의 흐름(설계 6.1). 번호는 설계의 검증 표다. */
class PartialCancelTest extends PartialCancelScenarios {

    /** 앱의 결제사 read timeout(2초)을 넘기는 지연. */
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

    @Autowired
    CancelService cancelService;
    @Autowired
    RecoveryWorker worker;

    /** itemRefs를 주지 않으면 본문 없는 취소다. */
    private CancelOutcome cancel(String key, long paymentId, String... itemRefs) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId,
                itemRefs.length == 0 ? null : List.of(itemRefs)));
    }

    private void fault(long paymentId, String action) {
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), action, OVER_READ_TIMEOUT_MILLIS);
    }

    private void recover() {
        assertThat(worker.runOnce("worker-partial")).isEqualTo(1);
    }

    /** C-1. */
    @Test
    void cancelingOneItemCancelsExactlyItsShares() {
        long paymentId = paidExample("O-8001");

        CancelOutcome outcome = cancel("c-1", paymentId, "B");

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(outcome.view().status().name()).isEqualTo("PAID");
        assertThat(outcome.view().canceledAmount()).isEqualTo(Money.won(34_000));
        assertThat(outcome.view().items())
                .extracting(ItemView::itemRef, ItemView::cardAmount, ItemView::pointAmount, ItemView::canceled)
                .containsExactly(tuple("A", Money.won(39_000), Money.won(12_000), false),
                        tuple("B", Money.won(26_000), Money.won(8_000), true));
        assertThat(cancelAttemptAmounts(paymentId)).containsExactly(26_000L);
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(26_000L);
        assertThat(legStates(paymentId)).containsExactly("CARD:APPROVED:26000", "POINT:APPROVED:8000");
        assertThat(canceledItems(paymentId)).containsExactly("B");
        assertThat(pointBalance()).isEqualTo(8_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);

        assertThat(cancel("c-2", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancelAttemptAmounts(paymentId)).containsExactly(26_000L, 39_000L);
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(26_000L, 39_000L);
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:65000", "POINT:CANCELED:20000");
        assertThat(pointBalance()).isEqualTo(20_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** C-3. */
    @Test
    void refundFollowsTheQuoteEvenIfItemPricesChange() {
        long paymentId = paidExample("O-8003");
        jdbcTemplate.update("UPDATE order_item SET list_amount = 999999, product_discount = 0");

        assertThat(cancel("c-1", paymentId, "B").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(providerCanceledAmounts(paymentId)).containsExactly(26_000L);
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:26000:8000");
    }

    /** C-6. */
    @Test
    void lostResponseOfSecondPartialCancelIsRecoveredOnce() {
        long paymentId = paidItems("O-8006", 0, 30_000, item("A", 30_000, 0), item("B", 30_000, 0),
                item("C", 30_000, 0));
        cancel("c-1", paymentId, "A");
        fault(paymentId, "DELAY_AFTER_SAVE");

        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        testTime.advance(Duration.ofSeconds(11));
        recover();

        assertThat(cancel("c-2", paymentId, "B").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:20000:10000", "COMPLETED:20000:10000");
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(20_000L, 20_000L);
        assertThat(restoreCount()).isEqualTo(2);
        assertThat(pointBalance()).isEqualTo(20_000);
    }

    /** C-7. */
    @Test
    void secondCancelThatNeverReachedProviderIsClosedAndCanBeRetried() {
        long paymentId = paidExample("O-8007");
        cancel("c-1", paymentId, "B");
        fault(paymentId, "DROP_BEFORE_SAVE");
        assertThat(cancel("c-2", paymentId, "A").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);

        testTime.advance(Duration.ofMinutes(6));
        recover();

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:26000:8000", "NOT_PROCESSED:39000:12000");
        assertThat(legStates(paymentId)).containsExactly("CARD:APPROVED:26000", "POINT:APPROVED:8000");
        assertThat(cancel("c-2", paymentId, "A").kind()).isEqualTo(CancelResultKind.REJECTED);

        assertThat(cancel("c-3", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(26_000L, 39_000L);
    }

    /** C-8, C-9. */
    @Test
    void rejectedSecondCancelKeepsTheFirstAndReplaysKeepTheirResults() {
        long paymentId = paidExample("O-8008");
        cancel("ok", paymentId, "B");
        fault(paymentId, "REJECT");

        assertThat(cancel("rejected", paymentId, "A").kind()).isEqualTo(CancelResultKind.REJECTED);

        assertThat(legStates(paymentId)).containsExactly("CARD:APPROVED:26000", "POINT:APPROVED:8000");
        assertThat(pointBalance()).isEqualTo(8_000);
        assertThat(restoreCount()).isEqualTo(1);
        assertThat(cancel("ok", paymentId, "B").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancel("rejected", paymentId, "A").kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(cancelAttemptAmounts(paymentId)).containsExactly(26_000L, 39_000L);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(2);
    }

    /** C-9a. */
    @Test
    void firstRequestReportsItsOwnPartialCancelWhenRecoveryWins() {
        long paymentId = paidExample("O-8009");
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            testTime.advance(Duration.ofSeconds(11));
            recover();
            return result;
        }).when(gateway).cancel(any(CancellationRequest.class));

        CancelOutcome outcome = cancel("c-1", paymentId, "B");

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(outcome.view().status().name()).isEqualTo("PAID");
    }

    /** C-9a: 복구가 확정한 뒤 다음 취소가 이미 시작된 경우. */
    @Test
    void firstRequestReportsItsOwnCancelWhileTheNextOneIsInProgress() {
        long paymentId = paidExample("O-8010");
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (first.getAndSet(false)) {
                testTime.advance(Duration.ofSeconds(11));
                recover();
                fault(paymentId, "DELAY_AFTER_SAVE");
                assertThat(cancel("c-2", paymentId, "A").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
            }
            return result;
        }).when(gateway).cancel(any(CancellationRequest.class));

        CancelOutcome outcome = cancel("c-1", paymentId, "B");

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(outcome.view().status().name()).isEqualTo("CANCELING");
    }

    /** C-11. */
    @Test
    void cancelWithoutBodyCancelsOnlyWhatIsLeft() {
        long paymentId = paidItems("O-8011", 0, 30_000, item("A", 30_000, 0), item("B", 30_000, 0),
                item("C", 30_000, 0));
        cancel("c-1", paymentId, "B");

        assertThat(cancel("c-2", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:20000:10000", "COMPLETED:40000:20000");
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(20_000L, 40_000L);
        assertThat(canceledItems(paymentId)).containsExactly("A", "B", "C");
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:60000", "POINT:CANCELED:30000");
        assertThat(pointBalance()).isEqualTo(30_000);
    }

    /** C-12: 포인트 단독 결제의 품목 취소는 결제사를 부르지 않는다. */
    @Test
    void itemsOfPointOnlyPaymentAreCanceledLocally() {
        long paymentId = paidItems("O-8012", 0, 30_000, item("A", 10_000, 0), item("B", 20_000, 0));
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        assertThat(cancel("c-1", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStates(paymentId)).containsExactly("POINT:APPROVED:10000");
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:0:10000");
        assertThat(mockGateway.stats().cancelCalls()).isZero();
    }

    /**
     * C-12: 회로가 열려 있어도 카드 몫이 0인 품목은 취소되고, 카드 몫이 있는 품목은 거절된다.
     * P와 Q는 1원씩이고 포인트 1점은 바이트 순으로 앞선 P가 받는다. P는 포인트만, Q는 카드만이다.
     */
    @Test
    void openCircuitBlocksOnlyItemsWithCardShare() {
        long paymentId = paidItems("O-8013", 0, 1, item("P", 1, 0), item("Q", 1, 0));
        providerCircuits.circuitBreaker("A").transitionToForcedOpenState();

        assertThatThrownBy(() -> cancel("c-q", paymentId, "Q"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PROVIDER_UNAVAILABLE));
        assertThat(cancelIdempotencyRows()).isZero();
        assertThat(cancel("c-p", paymentId, "P").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:0:1");
    }

    private void assertEntriesOfCancel(long paymentId, int cancelIndex, String... methods) {
        long cancelId = jdbcTemplate.queryForList("SELECT id FROM payment_cancel WHERE payment_id = ? ORDER BY id",
                Long.class, paymentId).get(cancelIndex);
        assertThat(jdbcTemplate.queryForList("SELECT l.method FROM payment_entry e JOIN payment_leg l"
                + " ON l.id = e.leg_id WHERE e.cancel_id = ? ORDER BY l.method", String.class, cancelId))
                .containsExactly(methods);
    }

    /** C-12a: 포인트가 먼저 다 취소되는 경우. */
    @Test
    void pointLegFinishesFirst() {
        long paymentId = paidItems("O-8014", 0, 1, item("P", 1, 0), item("Q", 1, 0));

        cancel("c-1", paymentId, "P");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStates(paymentId)).containsExactly("CARD:APPROVED:0", "POINT:CANCELED:1");
        assertEntriesOfCancel(paymentId, 0, "POINT");

        assertThat(cancel("c-2", paymentId, "Q").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:1", "POINT:CANCELED:1");
        assertEntriesOfCancel(paymentId, 1, "CARD");
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(1L);
    }

    /** C-12a: 카드가 먼저 다 취소되는 경우. */
    @Test
    void cardLegFinishesFirst() {
        long paymentId = paidItems("O-8015", 0, 1, item("P", 1, 0), item("Q", 1, 0));

        cancel("c-1", paymentId, "Q");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:1", "POINT:APPROVED:0");
        assertEntriesOfCancel(paymentId, 0, "CARD");

        assertThat(cancel("c-2", paymentId, "P").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStates(paymentId)).containsExactly("CARD:CANCELED:1", "POINT:CANCELED:1");
        assertEntriesOfCancel(paymentId, 1, "POINT");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }

    /** C-12b. */
    @Test
    void freeItemIsCanceledWithTheLastPaidItem() {
        long paymentId = paidItems("O-8016", 0, 0, item("A", 10_000, 0), item("GIFT", 1_000, 1_000));

        assertThatThrownBy(() -> cancel("c-gift", paymentId, "GIFT"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.NOTHING_TO_CANCEL));
        assertThat(cancel("c-a", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(canceledItems(paymentId)).containsExactly("A", "GIFT");
        assertThat(cancel("again", paymentId, "A").kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelStates(paymentId)).containsExactly("COMPLETED:10000:0");
        assertThat(providerCanceledAmounts(paymentId)).containsExactly(10_000L);
    }
}
