package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;

/** Payment 시작 시 요청된 수단별 금액 명세. */
public record LegSpec(PaymentMethod method, Money amount) {
}
