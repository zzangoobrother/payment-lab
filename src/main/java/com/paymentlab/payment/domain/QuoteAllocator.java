package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/** 쿠폰과 포인트를 품목별로 나눈다(설계 5.2). DB를 알지 못하는 계산만 한다. */
public final class QuoteAllocator {

    private static final Comparator<QuoteItem> BY_REF_BYTES = Comparator.comparing(
            item -> item.itemRef().getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned);

    private QuoteAllocator() {
    }

    /**
     * 쿠폰은 상품 할인 후 금액에, 포인트는 쿠폰까지 뺀 낼 금액에 비례해 나눈다. 카드 몫은 나머지다.
     * 결과는 itemRef의 UTF-8 바이트 순이다.
     *
     * @throws IllegalArgumentException 쿠폰이나 포인트가 나눌 수 있는 금액의 합보다 큰 경우
     */
    public static List<QuoteLine> allocate(List<QuoteItem> items, Money coupon, Money point) {
        List<QuoteItem> sorted = items.stream().sorted(BY_REF_BYTES).toList();
        List<Money> discounted = sorted.stream()
                .map(item -> item.listAmount().minus(item.productDiscount()))
                .toList();
        List<Money> coupons = split(coupon, discounted);
        List<Money> payable = IntStream.range(0, sorted.size())
                .mapToObj(i -> discounted.get(i).minus(coupons.get(i)))
                .toList();
        List<Money> points = split(point, payable);
        return IntStream.range(0, sorted.size())
                .mapToObj(i -> new QuoteLine(sorted.get(i).itemRef(), sorted.get(i).listAmount(),
                        sorted.get(i).productDiscount(), coupons.get(i), points.get(i),
                        payable.get(i).minus(points.get(i))))
                .toList();
    }

    /**
     * total을 weights에 비례해 나눈다. 버림한 뒤 모자란 원을 나머지가 큰 순서로 1원씩 주고,
     * 나머지가 같으면 앞선 것이 받는다. total이 weights의 합 이하이므로 각 몫은 자기 weight를 넘지 않는다.
     */
    private static List<Money> split(Money total, List<Money> weights) {
        BigInteger amount = BigInteger.valueOf(total.value());
        BigInteger weightSum = weights.stream()
                .map(weight -> BigInteger.valueOf(weight.value()))
                .reduce(BigInteger.ZERO, BigInteger::add);
        if (amount.compareTo(weightSum) > 0) {
            throw new IllegalArgumentException("나눌 금액이 품목 금액의 합보다 큽니다");
        }
        if (amount.signum() == 0) {
            return weights.stream().map(weight -> Money.ZERO).toList();
        }
        long[] shares = new long[weights.size()];
        List<BigInteger> remainders = new ArrayList<>(weights.size());
        long left = total.value();
        for (int i = 0; i < weights.size(); i++) {
            BigInteger[] divided = amount.multiply(BigInteger.valueOf(weights.get(i).value()))
                    .divideAndRemainder(weightSum);
            shares[i] = divided[0].longValueExact();
            remainders.add(divided[1]);
            left -= shares[i];
        }
        // 정렬이 안정적이라 나머지가 같으면 원래 순서가 유지된다
        IntStream.range(0, weights.size())
                .boxed()
                .sorted(Comparator.comparing((Integer i) -> remainders.get(i)).reversed())
                .limit(left)
                .forEach(i -> shares[i]++);
        return Arrays.stream(shares).mapToObj(Money::won).toList();
    }
}
