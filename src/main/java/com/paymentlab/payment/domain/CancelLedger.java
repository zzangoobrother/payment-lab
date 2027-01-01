package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import java.util.Objects;

/**
 * 취소 건 하나를 확정할 때 {@link Payment}가 검사하는 Leg 하나의 근거(I-03).
 *
 * @param authorization 승인 원장
 * @param share 이번 취소 건의 이 Leg 몫. 0일 수 있다
 * @param cancellation (Leg, 취소 건)으로 찾은 이번 원장. 없으면 null
 * @param statusBefore Leg를 바꾸기 직전의 상태
 * @param canceledBefore Leg를 바꾸기 직전의 누적 취소액
 * @param canceledTotal 이 Leg의 CANCEL 원장 합
 */
public record CancelLedger(PaymentLeg leg, PaymentEntry authorization, Money share, PaymentEntry cancellation,
        LegStatus statusBefore, Money canceledBefore, Money canceledTotal) {

    public CancelLedger {
        Objects.requireNonNull(leg, "Leg가 필요합니다");
        Objects.requireNonNull(share, "몫이 필요합니다");
        Objects.requireNonNull(statusBefore, "이전 상태가 필요합니다");
        Objects.requireNonNull(canceledBefore, "이전 누적액이 필요합니다");
        Objects.requireNonNull(canceledTotal, "원장 합이 필요합니다");
    }
}
