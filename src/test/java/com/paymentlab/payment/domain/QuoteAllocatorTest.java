package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 금액 확정본의 배분(설계 5.2). */
class QuoteAllocatorTest {

    /** 설계 5.2의 예시(C-1). */
    @Test
    void splitsCouponAndPointsByPayableAmount() {
        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("A", 60_000, 6_000), item("B", 40_000, 4_000)), won(5_000), won(20_000));

        assertThat(lines).containsExactly(
                line("A", 60_000, 6_000, 3_000, 12_000, 39_000),
                line("B", 40_000, 4_000, 2_000, 8_000, 26_000));
    }

    /** 1원을 셋으로 나누면 나머지가 모두 같으므로 itemRef가 가장 앞선 품목이 받는다. */
    @Test
    void leftoverGoesToSmallestRefWhenRemaindersTie() {
        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("c", 10, 0), item("B", 10, 0), item("a", 10, 0)), won(1), won(0));

        assertThat(lines).extracting(QuoteLine::itemRef).containsExactly("B", "a", "c");
        assertThat(lines).extracting(l -> l.couponDiscount().value()).containsExactly(1L, 0L, 0L);
    }

    /** String.compareTo는 보충 문자를 U+E000~U+FFFF보다 앞에 두지만 UTF-8 바이트 순은 뒤에 둔다. */
    @Test
    void ordersRefsByUtf8Bytes() {
        String fullWidth = "\uFF21";
        String supplementary = "\uD83D\uDE00";

        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item(supplementary, 10, 0), item(fullWidth, 10, 0)), won(1), won(0));

        assertThat(lines).extracting(QuoteLine::itemRef).containsExactly(fullWidth, supplementary);
        assertThat(lines).extracting(l -> l.couponDiscount().value()).containsExactly(1L, 0L);
    }

    /** 10원을 1:2로 나누면 3.33과 6.67이므로 나머지가 큰 뒤쪽 품목이 남은 1원을 받는다. */
    @Test
    void leftoverGoesToLargerRemainderFirst() {
        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("A", 100, 0), item("B", 200, 0)), won(10), won(0));

        assertThat(lines).extracting(l -> l.couponDiscount().value()).containsExactly(3L, 7L);
    }

    @Test
    void fullPointPaymentLeavesNoCardShare() {
        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("A", 60_000, 6_000), item("B", 40_000, 4_000)), won(5_000), won(85_000));

        assertThat(lines).containsExactly(
                line("A", 60_000, 6_000, 3_000, 51_000, 0),
                line("B", 40_000, 4_000, 2_000, 34_000, 0));
    }

    @Test
    void fullyDiscountedItemGetsNoShare() {
        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("A", 1_000, 1_000), item("B", 1_000, 0)), won(100), won(200));

        assertThat(lines).containsExactly(
                line("A", 1_000, 1_000, 0, 0, 0),
                line("B", 1_000, 0, 100, 200, 700));
    }

    @Test
    void allItemsFullyDiscountedSplitNothing() {
        assertThat(QuoteAllocator.allocate(List.of(item("A", 10, 10)), won(0), won(0)))
                .containsExactly(line("A", 10, 10, 0, 0, 0));
    }

    /** 곱이 long을 넘는 금액이다. */
    @Test
    void doesNotOverflowNearLongMaximum() {
        long half = Long.MAX_VALUE / 2;

        List<QuoteLine> lines = QuoteAllocator.allocate(
                List.of(item("A", half, 0), item("B", half, 0)), won(half), won(half));

        // half는 홀수라 쿠폰의 남은 1원은 A가 받고, 포인트가 낼 금액의 전부가 된다
        long quarter = half / 2;
        assertThat(lines).containsExactly(
                line("A", half, 0, quarter + 1, quarter, 0),
                line("B", half, 0, quarter, quarter + 1, 0));
    }

    @Test
    void rejectsCouponOverLimit() {
        assertThatThrownBy(() -> QuoteAllocator.allocate(List.of(item("A", 100, 10)), won(91), won(0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsPointOverLimit() {
        assertThatThrownBy(() -> QuoteAllocator.allocate(List.of(item("A", 100, 10)), won(20), won(71)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** C-2. 고정 seed의 무작위 주문 1,000건. 포인트 0원과 전액을 섞는다. */
    @Test
    void keepsInvariantsOnRandomOrders() {
        Random random = new Random(20270101L);
        for (int order = 0; order < 1_000; order++) {
            int size = 1 + random.nextInt(20);
            List<QuoteItem> items = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                long list = 1 + random.nextLong(100_000);
                items.add(item("I" + i, list, random.nextLong(list + 1)));
            }
            Collections.shuffle(items, random);
            long afterProduct = items.stream()
                    .mapToLong(i -> i.listAmount().value() - i.productDiscount().value()).sum();
            long coupon = random.nextLong(afterProduct + 1);
            long payable = afterProduct - coupon;
            long point = switch (order % 4) {
                case 0 -> 0;
                case 1 -> payable;
                default -> random.nextLong(payable + 1);
            };

            List<QuoteLine> lines = QuoteAllocator.allocate(items, won(coupon), won(point));

            String context = "order " + order;
            Map<String, QuoteItem> byRef = items.stream()
                    .collect(Collectors.toMap(QuoteItem::itemRef, Function.identity()));
            assertThat(lines).as(context).extracting(QuoteLine::itemRef)
                    .containsExactlyElementsOf(byRef.keySet().stream().sorted().toList());
            for (QuoteLine l : lines) {
                QuoteItem source = byRef.get(l.itemRef());
                assertThat(l.listAmount()).as(context).isEqualTo(source.listAmount());
                assertThat(l.productDiscount()).as(context).isEqualTo(source.productDiscount());
                // Money는 음수를 만들 수 없으므로 몫이 모두 0 이상이다
                assertThat(l.productDiscount().value() + l.couponDiscount().value() + l.pointAmount().value()
                        + l.cardAmount().value()).as(context).isEqualTo(l.listAmount().value());
            }
            assertThat(lines.stream().mapToLong(l -> l.couponDiscount().value()).sum()).as(context)
                    .isEqualTo(coupon);
            assertThat(lines.stream().mapToLong(l -> l.pointAmount().value()).sum()).as(context).isEqualTo(point);
            assertThat(lines.stream().mapToLong(l -> l.cardAmount().value()).sum()).as(context)
                    .isEqualTo(payable - point);
        }
    }

    private static Money won(long value) {
        return Money.won(value);
    }

    private static QuoteItem item(String ref, long list, long productDiscount) {
        return new QuoteItem(ref, won(list), won(productDiscount));
    }

    private static QuoteLine line(String ref, long list, long productDiscount, long coupon, long point, long card) {
        return new QuoteLine(ref, won(list), won(productDiscount), won(coupon), won(point), won(card));
    }
}
