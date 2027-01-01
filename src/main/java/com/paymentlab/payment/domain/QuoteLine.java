package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;

/** 품목별 배분 결과. 정상가 = 상품 할인 + 쿠폰 + 포인트 + 카드다. */
public record QuoteLine(String itemRef, Money listAmount, Money productDiscount, Money couponDiscount,
        Money pointAmount, Money cardAmount) {
}
