package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 취소 건 하나가 예약 배분 하나에서 복원한 몫. 변경되지 않는다. */
@Entity
@Table(name = "point_restore_lot")
public class PointRestoreLot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "cancel_id", nullable = false)
    private long cancelId;

    @Column(name = "reservation_lot_id", nullable = false)
    private long reservationLotId;

    @Column(nullable = false)
    private Money amount;

    protected PointRestoreLot() {
    }

    private PointRestoreLot(long cancelId, long reservationLotId, Money amount) {
        this.cancelId = cancelId;
        this.reservationLotId = reservationLotId;
        this.amount = amount;
    }

    public static PointRestoreLot of(long cancelId, long reservationLotId, Money amount) {
        return new PointRestoreLot(cancelId, reservationLotId, Amounts.requirePositive(amount));
    }

    public Long id() {
        return id;
    }

    public long reservationLotId() {
        return reservationLotId;
    }

    public Money amount() {
        return amount;
    }
}
