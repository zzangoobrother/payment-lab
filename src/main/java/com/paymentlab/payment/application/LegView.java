package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.money.Money;

/** 결제 조회용 Leg 한 줄. */
public record LegView(PaymentMethod method, Money amount, LegStatus status, Money canceledAmount) {
}
