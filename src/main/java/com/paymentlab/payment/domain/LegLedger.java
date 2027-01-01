package com.paymentlab.payment.domain;

import java.util.Objects;

/**
 * 승인을 확정할 때의 Leg 하나와 그 원장 근거 묶음. authorization은 승인 원장이고, cancellation은 취소 원장이
 * 섞이지 않았는지 보기 위한 값이라 null이어야 한다. 근거의 유효성은 {@link Payment}가 검사한다.
 * 취소의 근거는 {@link CancelLedger}다.
 */
public record LegLedger(PaymentLeg leg, PaymentEntry authorization, PaymentEntry cancellation) {

    public LegLedger {
        Objects.requireNonNull(leg, "Leg가 필요합니다");
    }
}
