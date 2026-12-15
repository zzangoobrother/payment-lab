package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;

/** 결제 조회용 읽기 모델. */
public record PaymentView(long paymentId, PaymentStatus status, Money amount, List<LegView> legs,
        Instant updatedAt) {
}
