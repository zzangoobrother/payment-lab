package com.paymentlab.payment.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;

/** 결제 조회용 읽기 모델. 확정본이 없는 결제는 items가 비며 JSON에서 뺀다. */
public record PaymentView(long paymentId, PaymentStatus status, Money amount, Money canceledAmount,
        List<LegView> legs, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ItemView> items, Instant updatedAt) {

    /** 취소 누적액은 Leg의 합이다. */
    static PaymentView of(long paymentId, PaymentStatus status, Money amount, List<LegView> legs,
            List<ItemView> items, Instant updatedAt) {
        Money canceled = Money.sum(legs.stream().map(LegView::canceledAmount).toList());
        return new PaymentView(paymentId, status, amount, canceled, legs, items, updatedAt);
    }
}
