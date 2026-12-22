package com.paymentlab.payment.domain;

import java.util.Objects;

/**
 * Leg 하나와 그 원장 근거 묶음. authorization은 승인 원장, cancellation은 취소 원장이며
 * 취소 전이면 cancellation은 null이다. 근거의 유효성은 {@link Payment}가 검사한다.
 */
public record LegLedger(PaymentLeg leg, PaymentEntry authorization, PaymentEntry cancellation) {

    public LegLedger {
        Objects.requireNonNull(leg, "Leg가 필요합니다");
    }
}
