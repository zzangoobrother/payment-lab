package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 예약이 어느 Lot에서 얼마를 가져갔는지의 기록. 확정·해제·복원이 이 배분을 그대로 쓴다. */
@Entity
@Table(name = "point_reservation_lot")
public class PointReservationLot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reservation_id", nullable = false)
    private long reservationId;

    @Column(name = "lot_id", nullable = false)
    private long lotId;

    @Column(nullable = false)
    private Money amount;

    protected PointReservationLot() {
    }

    private PointReservationLot(long reservationId, long lotId, Money amount) {
        this.reservationId = reservationId;
        this.lotId = lotId;
        this.amount = amount;
    }

    public static PointReservationLot of(long reservationId, LotAllocation allocation) {
        return new PointReservationLot(reservationId, allocation.lotId(),
                Amounts.requirePositive(allocation.amount()));
    }

    public Long id() {
        return id;
    }

    public long reservationId() {
        return reservationId;
    }

    public long lotId() {
        return lotId;
    }

    public Money amount() {
        return amount;
    }
}
