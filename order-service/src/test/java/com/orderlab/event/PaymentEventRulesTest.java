package com.orderlab.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.orderlab.event.PaymentEventRules.Decision;
import com.orderlab.event.PaymentEventRules.OrderState;
import com.orderlab.event.PaymentEventRules.Reason;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** 설계 5.7의 판정. 기준 주문은 85,000원, 품목 A·B이고 첫 취소는 B(카드 26,000, 포인트 8,000)다. */
class PaymentEventRulesTest {

    private static final long AMOUNT = 85_000;

    private static final OrderState PENDING = order("PAYMENT_PENDING", null, 0, 0, item("A"), item("B"));
    private static final OrderState PAID = order("PAID", 10L, 0, 1, item("A"), item("B"));
    private static final OrderState PARTIAL =
            order("PARTIALLY_CANCELED", 10L, 34_000, 2, item("A"), canceled("B"));
    private static final OrderState NO_ITEMS = order("PAID", 10L, 0, 1);

    private static OrderState order(String status, Long paymentId, long canceledAmount, long lastSequence,
            OrderState.Item... items) {
        return new OrderState("r-1", AMOUNT, status, paymentId, canceledAmount, lastSequence, Arrays.asList(items));
    }

    private static OrderState.Item item(String itemRef) {
        return new OrderState.Item(itemRef, false);
    }

    private static OrderState.Item canceled(String itemRef) {
        return new OrderState.Item(itemRef, true);
    }

    private static PaymentEvent paid(long sequence) {
        return event(PaymentEvent.Type.PAYMENT_PAID, sequence, 10, "r-1", AMOUNT, null);
    }

    private static PaymentEvent cancel(long sequence, long card, long point, long total, String... itemRefs) {
        return event(PaymentEvent.Type.PAYMENT_CANCELED, sequence, 10, "r-1", AMOUNT,
                new PaymentEvent.Cancel(3, card, point, List.of(itemRefs), total));
    }

    private static PaymentEvent event(PaymentEvent.Type type, long sequence, long paymentId, String registrationId,
            long amount, PaymentEvent.Cancel cancel) {
        return new PaymentEvent("E-" + sequence, type, sequence, Instant.EPOCH, paymentId, "ONLINE", "O-1",
                registrationId, amount, cancel);
    }

    @Test
    void paidThenPartialThenFull() {
        assertThat(PaymentEventRules.decide(PENDING, paid(1)))
                .isEqualTo(new Decision.Apply("PAID", 0, List.of()));
        assertThat(PaymentEventRules.decide(PAID, cancel(2, 26_000, 8_000, 34_000, "B")))
                .isEqualTo(new Decision.Apply("PARTIALLY_CANCELED", 34_000, List.of("B")));
        assertThat(PaymentEventRules.decide(PARTIAL, cancel(3, 40_000, 11_000, AMOUNT, "A")))
                .isEqualTo(new Decision.Apply("CANCELED", AMOUNT, List.of("A")));
    }

    static Stream<Arguments> rejects() {
        PaymentEvent.Type canceled = PaymentEvent.Type.PAYMENT_CANCELED;
        PaymentEvent.Cancel partialB = new PaymentEvent.Cancel(3, 26_000, 8_000, List.of("B"), 34_000);
        return Stream.of(
                arguments("금액 다름", PENDING,
                        event(PaymentEvent.Type.PAYMENT_PAID, 1, 10, "r-1", AMOUNT + 1, null), Reason.AMOUNT),
                arguments("취소의 금액 다름", PAID,
                        event(canceled, 2, 10, "r-1", AMOUNT - 1, partialB), Reason.AMOUNT),
                arguments("다른 registrationId", PENDING,
                        event(PaymentEvent.Type.PAYMENT_PAID, 1, 10, "r-2", AMOUNT, null), Reason.REGISTRATION),
                arguments("결제 전 취소", PENDING, cancel(1, 26_000, 8_000, 34_000, "B"), Reason.STATUS),
                arguments("전액 취소 뒤의 취소",
                        order("CANCELED", 10L, AMOUNT, 2, canceled("A"), canceled("B")),
                        cancel(3, 1, 0, AMOUNT + 1, "A"), Reason.STATUS),
                arguments("다른 paymentId", PAID,
                        event(canceled, 2, 11, "r-1", AMOUNT, partialB), Reason.PAYMENT_ID),
                arguments("카드 음수", PAID, cancel(2, -1_000, 2_000, 1_000, "B"), Reason.CANCEL_AMOUNT),
                arguments("포인트 음수", PAID, cancel(2, 2_000, -1_000, 1_000, "B"), Reason.CANCEL_AMOUNT),
                arguments("둘 다 0", PAID, cancel(2, 0, 0, 0, "B"), Reason.CANCEL_AMOUNT),
                arguments("누적액 불일치", PAID, cancel(2, 26_000, 8_000, 34_001, "B"), Reason.CANCEL_AMOUNT),
                arguments("누적액 초과", PARTIAL, cancel(3, 51_000, 1, AMOUNT + 1, "A"), Reason.CANCEL_AMOUNT),
                arguments("합이 넘침", PAID,
                        cancel(2, Long.MAX_VALUE, Long.MAX_VALUE, -2, "B"), Reason.CANCEL_AMOUNT),
                arguments("중복 품목", PAID, cancel(2, 26_000, 8_000, 34_000, "B", "B"), Reason.ITEMS),
                arguments("모르는 품목", PAID, cancel(2, 26_000, 8_000, 34_000, "C"), Reason.ITEMS),
                arguments("이미 취소한 품목", PARTIAL, cancel(3, 1_000, 0, 35_000, "B"), Reason.ITEMS),
                arguments("전액인데 품목이 남음", PAID, cancel(2, 85_000, 0, AMOUNT, "B"), Reason.ITEMS),
                arguments("품목은 끝났는데 금액이 남음", PAID,
                        cancel(2, 26_000, 8_000, 34_000, "A", "B"), Reason.ITEMS),
                arguments("품목 있는 주문에 빈 목록", PAID, cancel(2, 26_000, 8_000, 34_000), Reason.ITEMS),
                arguments("품목 없는 주문에 품목", NO_ITEMS, cancel(2, 85_000, 0, AMOUNT, "A"), Reason.ITEMS),
                arguments("품목 없는 주문의 일부 취소", NO_ITEMS, cancel(2, 26_000, 8_000, 34_000), Reason.ITEMS),
                arguments("이미 PAID인 주문에 순번 2의 PAYMENT_PAID", PAID, paid(2), Reason.STATUS));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void rejects(String name, OrderState order, PaymentEvent event, Reason reason) {
        assertThat(PaymentEventRules.decide(order, event)).isEqualTo(new Decision.Reject(reason));
    }

    @Test
    void fullCancelOfOrderWithoutItems() {
        assertThat(PaymentEventRules.decide(NO_ITEMS, cancel(2, 85_000, 0, AMOUNT)))
                .isEqualTo(new Decision.Apply("CANCELED", AMOUNT, List.of()));
    }

    @Test
    void zeroWonItemIncludedInLastCancel() {
        OrderState order = order("PARTIALLY_CANCELED", 10L, 34_000, 2, item("A"), canceled("B"), item("C-0원"));

        assertThat(PaymentEventRules.decide(order, cancel(3, 51_000, 0, AMOUNT, "A", "C-0원")))
                .isEqualTo(new Decision.Apply("CANCELED", AMOUNT, List.of("A", "C-0원")));
    }

    @Test
    void sequence() {
        // 마지막 순번은 2다
        assertThat(PaymentEventRules.decide(PARTIAL, cancel(4, 1_000, 0, 35_000, "A")))
                .isEqualTo(new Decision.Gap());
        for (long past : new long[] {2, 1}) {
            assertThat(PaymentEventRules.decide(PARTIAL, cancel(past, 51_000, 0, AMOUNT, "A")))
                    .isEqualTo(new Decision.Reject(Reason.SEQUENCE));
        }
    }
}
