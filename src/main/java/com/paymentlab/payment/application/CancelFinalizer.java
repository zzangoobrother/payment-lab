package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.CancelLedger;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.domain.PaymentCancelItem;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.PaymentCancelItemRepository;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 취소 건 하나의 확정 중 공통 부분. TX1(카드 몫 0), TX2, 복구가 함께 쓴다. 호출자의 트랜잭션에 참여한다.
 * 호출자가 Payment와 (있으면) CARD Leg를, 카드 몫이 있으면 Attempt와 복구 작업까지 잠근 뒤에 부른다.
 * 여기서 POINT Leg → 예약 → 계정 → Lot 순으로 잠근다. 근거 검사(I-03)가 실패하면 예외로 전체가 롤백된다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class CancelFinalizer {

    private final PaymentEntryRepository entries;
    private final PointLegSettlement pointLegs;
    private final PaymentCancelItemRepository cancelItems;
    private final PaymentEvents events;

    public CancelFinalizer(PaymentEntryRepository entries, PointLegSettlement pointLegs,
            PaymentCancelItemRepository cancelItems, PaymentEvents events) {
        this.entries = entries;
        this.pointLegs = pointLegs;
        this.cancelItems = cancelItems;
        this.events = events;
    }

    /** Leg를 바꾸기 직전의 상태와 누적액. */
    private record Before(PaymentLeg leg, Money share, LegStatus status, Money canceled) {

        static Before of(PaymentLeg leg, Money share) {
            return new Before(leg, share, leg.status(), leg.canceledAmount());
        }
    }

    /**
     * POINT Leg 복원, Leg 누적액 갱신, 품목 완료, 취소 건 완료, Payment 전이까지 한다.
     *
     * @param cardLeg 카드 Leg가 없는 결제면 null
     * @param cardEntry 호출자가 먼저 저장한 카드 취소 원장. 카드 몫이 0이면 null
     */
    public void complete(Payment payment, PaymentCancel cancel, PaymentLeg cardLeg, PaymentEntry cardEntry,
            Instant now) {
        requireBelongsTo(cancel, payment);
        boolean cardShare = cancel.cardAmount().isPositive();
        if (cardShare != (cardEntry != null) || (cardShare && cardLeg == null)) {
            throw new IllegalStateException("카드 몫과 카드 취소 원장이 맞지 않습니다: cancelId=" + cancel.id());
        }
        List<Before> legs = new ArrayList<>();
        if (cardLeg != null) {
            legs.add(Before.of(cardLeg, cancel.cardAmount()));
            if (cardShare) {
                cardLeg.completeCancel(cancel.cardAmount());
            }
        }
        PaymentLeg pointLeg = pointLegs.lockPointLeg(payment.id()).orElse(null);
        if (pointLeg != null) {
            legs.add(Before.of(pointLeg, cancel.pointAmount()));
        }
        if (cancel.pointAmount().isPositive()) {
            if (pointLeg == null) {
                throw new IllegalStateException("포인트 몫이 있는데 POINT Leg가 없습니다: cancelId=" + cancel.id());
            }
            pointLegs.restore(payment, pointLeg, cancel.id(), cancel.pointAmount(), now);
            pointLeg.cancelPoint(cancel.pointAmount());
        }
        // 몫이 0인 Leg는 바꾸지 않지만 근거에는 넣는다
        List<CancelLedger> ledgers = legs.stream().map(before -> ledgerOf(cancel.id(), before)).toList();
        cancelItems.findByCancelId(cancel.id()).forEach(PaymentCancelItem::complete);
        cancel.complete(now);
        payment.completeCancel(cancel.id(), ledgers, now);
        events.canceled(payment, cancel,
                Money.sum(legs.stream().map(before -> before.leg().canceledAmount()).toList()), now);
    }

    /** 다른 결제의 취소 건으로는 아무것도 바꾸지 않는다. 메시지에는 ID만 담는다. */
    static void requireBelongsTo(PaymentCancel cancel, Payment payment) {
        if (cancel.paymentId() != payment.id()) {
            throw new IllegalStateException(
                    "취소 건이 결제에 속하지 않습니다: cancelId=" + cancel.id() + ", paymentId=" + payment.id());
        }
    }

    /** 승인 원장이 없으면 Payment의 I-03 검사가 거부한다. 이번 원장은 몫과 상관없이 DB에서 찾는다. */
    private CancelLedger ledgerOf(long cancelId, Before before) {
        long legId = before.leg().id();
        return new CancelLedger(before.leg(), entries.findAuthorization(legId).orElse(null), before.share(),
                entries.findCancellation(legId, cancelId).orElse(null), before.status(), before.canceled(),
                Money.won(entries.sumCanceled(legId)));
    }
}
