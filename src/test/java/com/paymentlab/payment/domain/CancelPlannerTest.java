package com.paymentlab.payment.domain;

import static com.paymentlab.payment.domain.CancelStatus.COMPLETED;
import static com.paymentlab.payment.domain.CancelStatus.IN_PROGRESS;
import static com.paymentlab.payment.domain.PaymentStatus.CANCELED;
import static com.paymentlab.payment.domain.PaymentStatus.CANCELING;
import static com.paymentlab.payment.domain.PaymentStatus.PAID;
import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.domain.CancelPlanner.CancelPlan;
import com.paymentlab.payment.domain.CancelPlanner.CancelPlan.AlreadyCanceled;
import com.paymentlab.payment.domain.CancelPlanner.CancelPlan.Observe;
import com.paymentlab.payment.domain.CancelPlanner.CancelPlan.Refuse;
import com.paymentlab.payment.domain.CancelPlanner.CancelPlan.Start;
import com.paymentlab.payment.domain.CancelPlanner.CancelState;
import com.paymentlab.payment.domain.CancelPlanner.LineState;
import com.paymentlab.shared.money.Money;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 설계 5.3의 판정 표. 품목 A(카드 39,000·포인트 12,000)와 B(26,000·8,000)를 쓴다. */
class CancelPlannerTest {

    private static final List<LineState> TWO = lines(line(1, "A", 39_000, 12_000), line(2, "B", 26_000, 8_000));

    private static Money won(long value) {
        return Money.won(value);
    }

    private static LineState line(long id, String ref, long card, long point) {
        return new LineState(id, ref, won(card), won(point));
    }

    private static List<LineState> lines(LineState... lines) {
        return List.of(lines);
    }

    private static List<CancelState> noCancels() {
        return List.of();
    }

    private static CancelPlan plan(PaymentStatus status, List<LineState> lines, List<CancelState> cancels,
            List<String> itemRefs) {
        return CancelPlanner.plan(status, lines, cancels, itemRefs);
    }

    @Test
    void row1PaymentThatCannotBeCanceledIsRefused() {
        for (PaymentStatus status : PaymentStatus.values()) {
            if (status == PAID || status == CANCELING || status == CANCELED) {
                continue;
            }
            for (List<String> itemRefs : java.util.Arrays.asList(null, List.of("A"), List.of("없음"))) {
                assertThat(plan(status, TWO, noCancels(), itemRefs))
                        .isEqualTo(new Refuse(PaymentErrorCode.PAYMENT_NOT_CANCELABLE));
            }
        }
    }

    @Test
    void row2CancelWithoutBodyOnCanceledPaymentIsAlreadyCanceled() {
        assertThat(plan(CANCELED, TWO, List.of(new CancelState(7, COMPLETED, Set.of(1L, 2L))), null))
                .isEqualTo(new AlreadyCanceled());
        assertThat(plan(CANCELED, lines(), noCancels(), null)).isEqualTo(new AlreadyCanceled());
    }

    @Test
    void row3ItemsOnPaymentWithoutQuoteAreRefused() {
        for (PaymentStatus status : List.of(PAID, CANCELING, CANCELED)) {
            assertThat(plan(status, lines(), noCancels(), List.of("A")))
                    .isEqualTo(new Refuse(PaymentErrorCode.PARTIAL_CANCEL_NOT_SUPPORTED));
        }
    }

    @Test
    void row4UnknownItemIsRefusedAndRefsAreCaseSensitive() {
        assertThat(plan(PAID, TWO, noCancels(), List.of("A", "C")))
                .isEqualTo(new Refuse(PaymentErrorCode.UNKNOWN_ITEM));
        assertThat(plan(PAID, TWO, noCancels(), List.of("a")))
                .isEqualTo(new Refuse(PaymentErrorCode.UNKNOWN_ITEM));
    }

    @Test
    void row5OnlyFreeItemsHaveNothingToCancel() {
        List<LineState> lines = lines(line(1, "A", 10_000, 0), line(2, "GIFT", 0, 0));

        assertThat(plan(PAID, lines, noCancels(), List.of("GIFT")))
                .isEqualTo(new Refuse(PaymentErrorCode.NOTHING_TO_CANCEL));
    }

    @Test
    void row6SameItemsAsOpenOrCompletedCancelAreObserved() {
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(7, IN_PROGRESS, Set.of(2L))), List.of("B")))
                .isEqualTo(new Observe(7));
        assertThat(plan(PAID, TWO, List.of(new CancelState(7, COMPLETED, Set.of(2L))), List.of("B")))
                .isEqualTo(new Observe(7));
        // 다른 취소가 진행 중이어도 완료된 같은 집합이 먼저다
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(7, COMPLETED, Set.of(2L)),
                new CancelState(8, IN_PROGRESS, Set.of(1L))), List.of("B"))).isEqualTo(new Observe(7));
    }

    @Test
    void row7AnotherCancelInProgressIsRefused() {
        List<CancelState> open = List.of(new CancelState(7, IN_PROGRESS, Set.of(2L)));

        assertThat(plan(CANCELING, TWO, open, List.of("A")))
                .isEqualTo(new Refuse(PaymentErrorCode.CANCEL_IN_PROGRESS));
        assertThat(plan(CANCELING, TWO, open, List.of("A", "B")))
                .isEqualTo(new Refuse(PaymentErrorCode.CANCEL_IN_PROGRESS));
    }

    @Test
    void row8CompletedItemIsRefused() {
        List<CancelState> done = List.of(new CancelState(7, COMPLETED, Set.of(2L)));

        assertThat(plan(PAID, TWO, done, List.of("A", "B")))
                .isEqualTo(new Refuse(PaymentErrorCode.ITEM_ALREADY_CANCELED));
    }

    @Test
    void row9StartsWithSharesOfTheTargetItems() {
        assertThat(plan(PAID, TWO, noCancels(), List.of("B")))
                .isEqualTo(new Start(won(26_000), won(8_000), List.of(2L)));
        assertThat(plan(PAID, TWO, noCancels(), null))
                .isEqualTo(new Start(won(65_000), won(20_000), List.of(1L, 2L)));
        assertThat(plan(PAID, TWO, List.of(new CancelState(7, COMPLETED, Set.of(2L))), null))
                .isEqualTo(new Start(won(39_000), won(12_000), List.of(1L)));
        // 확정본이 없으면 금액은 호출자가 Leg에서 채운다
        assertThat(plan(PAID, lines(), noCancels(), null)).isEqualTo(new Start(won(0), won(0), List.of()));
    }

    @Test
    void paymentWithoutQuoteInProgressIsObserved() {
        assertThat(plan(CANCELING, lines(), List.of(new CancelState(7, IN_PROGRESS, Set.of())), null))
                .isEqualTo(new Observe(7));
    }

    /** C-12b. 0원 품목을 남긴 채 결제가 전액 취소되면 그 품목은 영구히 취소할 수 없다. */
    @Test
    void lastPaidItemTakesFreeItemsWithIt() {
        CancelPlan plan = plan(PAID, lines(line(1, "A", 10_000, 0), line(2, "GIFT", 0, 0)), noCancels(),
                List.of("A"));

        assertThat(plan).isEqualTo(new Start(won(10_000), won(0), List.of(1L, 2L)));
    }

    @Test
    void freeItemStaysWhilePaidItemsRemain() {
        List<LineState> lines = lines(line(1, "A", 10_000, 0), line(2, "B", 0, 5_000), line(3, "GIFT", 0, 0));

        assertThat(plan(PAID, lines, noCancels(), List.of("A")))
                .isEqualTo(new Start(won(10_000), won(0), List.of(1L)));
        assertThat(plan(PAID, lines, noCancels(), List.of("A", "GIFT")))
                .isEqualTo(new Start(won(10_000), won(0), List.of(1L, 3L)));
    }

    /** 0원 품목은 양쪽에서 빼고 비교하므로(6행) 요청에 섞여 있어도 같은 취소를 관찰한다. */
    @Test
    void freeItemInRequestDoesNotChangeWhichCancelIsObserved() {
        List<LineState> lines = lines(line(1, "A", 10_000, 0), line(2, "B", 0, 5_000), line(3, "GIFT", 0, 0));

        assertThat(plan(PAID, lines, List.of(new CancelState(7, COMPLETED, Set.of(1L))), List.of("A", "GIFT")))
                .isEqualTo(new Observe(7));
    }

    @Test
    void sameItemsAsCompletedCancelAreObservedEvenIfItTookFreeItems() {
        CancelPlan plan = plan(CANCELED, lines(line(1, "A", 10_000, 0), line(2, "GIFT", 0, 0)),
                List.of(new CancelState(7, COMPLETED, Set.of(1L, 2L))), List.of("A"));

        assertThat(plan).isEqualTo(new Observe(7));
    }

    @Test
    void cancelWithoutBodyObservesOnlyTheCancelOfAllRemainingItems() {
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(7, IN_PROGRESS, Set.of(2L))), null))
                .isEqualTo(new Refuse(PaymentErrorCode.CANCEL_IN_PROGRESS));
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(7, IN_PROGRESS, Set.of(1L, 2L))), null))
                .isEqualTo(new Observe(7));
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(6, COMPLETED, Set.of(2L)),
                new CancelState(7, IN_PROGRESS, Set.of(1L))), null)).isEqualTo(new Observe(7));
    }

    @Test
    void itemOrderDoesNotMatter() {
        assertThat(plan(PAID, TWO, noCancels(), List.of("B", "A")))
                .isEqualTo(plan(PAID, TWO, noCancels(), List.of("A", "B")));
        assertThat(plan(CANCELING, TWO, List.of(new CancelState(7, IN_PROGRESS, Set.of(2L, 1L))),
                List.of("B", "A"))).isEqualTo(new Observe(7));
    }
}
