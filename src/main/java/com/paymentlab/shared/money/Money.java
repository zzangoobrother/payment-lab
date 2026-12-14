package com.paymentlab.shared.money;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Collection;

/**
 * 원화(KRW) 금액 값 타입. 내부 표현은 0 이상의 long이다.
 * record의 equals가 값 비교이므로 BigDecimal의 scale 문제가 없다.
 */
public record Money(@JsonValue long value) implements Comparable<Money> {

    public static final Money ZERO = new Money(0);

    public Money {
        if (value < 0) {
            throw new IllegalArgumentException("금액은 음수일 수 없습니다: " + value);
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static Money won(long value) {
        return new Money(value);
    }

    public Money plus(Money other) {
        return new Money(Math.addExact(value, other.value));
    }

    public Money minus(Money other) {
        return new Money(value - other.value);
    }

    public boolean isPositive() {
        return value > 0;
    }

    public boolean isGreaterThan(Money other) {
        return value > other.value;
    }

    public static Money sum(Collection<Money> amounts) {
        Money total = ZERO;
        for (Money amount : amounts) {
            total = total.plus(amount);
        }
        return total;
    }

    @Override
    public int compareTo(Money other) {
        return Long.compare(value, other.value);
    }
}
