package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;

/** 포인트 엔티티가 공유하는 금액 검사. */
final class Amounts {

    private Amounts() {
    }

    static Money requirePositive(Money amount) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("포인트 금액은 0보다 커야 합니다");
        }
        return amount;
    }

    /** amount가 limit를 넘으면 IllegalStateException. 호출자는 상태를 바꾸기 전에 검사한다. */
    static void requireWithin(Money amount, Money limit, String message) {
        if (requirePositive(amount).isGreaterThan(limit)) {
            throw new IllegalStateException(message);
        }
    }
}
