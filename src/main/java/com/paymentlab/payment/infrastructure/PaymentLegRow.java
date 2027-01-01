package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;

/** Payment와 Leg를 JOIN으로 한 번에 읽은 행. 조회 모델 조립용이다. */
public record PaymentLegRow(long paymentId, PaymentStatus paymentStatus, Money paymentAmount, Instant updatedAt,
        PaymentMethod method, Money legAmount, LegStatus legStatus, Money legCanceledAmount, Channel channel,
        long memberId) {
}
