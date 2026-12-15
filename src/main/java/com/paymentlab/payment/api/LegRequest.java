package com.paymentlab.payment.api;

import com.paymentlab.payment.domain.PaymentMethod;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** 결제 요청의 수단별 금액. HTTP 경계에서는 long으로 받고 컨트롤러에서 Money로 바꾼다. */
public record LegRequest(@NotNull PaymentMethod method, @Positive long amount) {
}
