package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;

/** Lot 하나에서 가져갈 금액. */
public record LotAllocation(long lotId, Money amount) {
}
