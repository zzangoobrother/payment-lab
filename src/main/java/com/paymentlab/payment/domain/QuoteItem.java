package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;

/** 배분 전의 주문 품목. 상품 할인은 정상가를 넘지 않는다. */
public record QuoteItem(String itemRef, Money listAmount, Money productDiscount) {
}
