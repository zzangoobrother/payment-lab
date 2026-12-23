package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** POINT Leg 하나의 포인트 예약. Leg당 하나만 만든다. */
@Entity
@Table(name = "point_reservation")
public class PointReservation {

    /** 예약 TTL. 저장만 하며 이 값으로 해제하는 작업은 없다(설계 5.4). */
    private static final Duration TTL = Duration.ofMinutes(30);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "leg_id", nullable = false)
    private long legId;

    @Column(name = "member_id", nullable = false)
    private long memberId;

    @Column(nullable = false)
    private Money amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private PointReservationStatus status;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PointReservation() {
    }

    private PointReservation(long legId, long memberId, Money amount, Instant now) {
        this.legId = legId;
        this.memberId = memberId;
        this.amount = amount;
        this.status = PointReservationStatus.HELD;
        this.expiresAt = now.plus(TTL);
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static PointReservation hold(long legId, long memberId, Money amount, Instant now) {
        return new PointReservation(legId, memberId, Amounts.requirePositive(amount),
                now.truncatedTo(ChronoUnit.MICROS));
    }

    public boolean confirm(Instant now) {
        return transition(PointReservationStatus.HELD, PointReservationStatus.CONFIRMED, now);
    }

    public boolean release(Instant now) {
        return transition(PointReservationStatus.HELD, PointReservationStatus.RELEASED, now);
    }

    public boolean restore(Instant now) {
        return transition(PointReservationStatus.CONFIRMED, PointReservationStatus.RESTORED, now);
    }

    /** 이미 목표 상태면 아무것도 바꾸지 않고 false, 전이하면 true. 그 밖의 상태면 예외. */
    private boolean transition(PointReservationStatus from, PointReservationStatus to, Instant now) {
        if (status == to) {
            return false;
        }
        if (status != from) {
            throw new IllegalStateException("예약 상태 전이 불가: " + status + " -> " + to);
        }
        this.status = to;
        this.updatedAt = now.truncatedTo(ChronoUnit.MICROS);
        return true;
    }

    public Long id() {
        return id;
    }

    public long legId() {
        return legId;
    }

    public long memberId() {
        return memberId;
    }

    public Money amount() {
        return amount;
    }

    public PointReservationStatus status() {
        return status;
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
