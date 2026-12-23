package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** 적립 한 건. 유효기간과 남은 금액, 그중 예약된 금액을 관리한다. */
@Entity
@Table(name = "point_lot")
public class PointLot {

    private static final int MAX_EARN_REF_LENGTH = 64;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "member_id", nullable = false)
    private long memberId;

    @Column(name = "earn_ref", nullable = false, length = 64)
    private String earnRef;

    @Column(name = "earned_amount", nullable = false)
    private Money earnedAmount;

    @Column(nullable = false)
    private Money remaining;

    @Column(nullable = false)
    private Money reserved;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PointLot() {
    }

    private PointLot(long memberId, String earnRef, Money amount, Instant expiresAt, Instant now) {
        this.memberId = memberId;
        this.earnRef = earnRef;
        this.earnedAmount = amount;
        this.remaining = amount;
        this.reserved = Money.ZERO;
        this.expiresAt = expiresAt;
        this.createdAt = now;
    }

    /** 유효기간이 미래인지는 적립 요청을 받는 쪽이 판정한다. */
    public static PointLot earn(long memberId, String earnRef, Money amount, Instant expiresAt, Instant now) {
        if (earnRef == null || earnRef.isBlank() || earnRef.length() > MAX_EARN_REF_LENGTH) {
            throw new IllegalArgumentException("earnRef는 공백 아닌 " + MAX_EARN_REF_LENGTH + "자 이하여야 합니다");
        }
        return new PointLot(memberId, earnRef, Amounts.requirePositive(amount),
                expiresAt.truncatedTo(ChronoUnit.MICROS), now.truncatedTo(ChronoUnit.MICROS));
    }

    public void reserve(Money amount) {
        Amounts.requireWithin(amount, spendable(), "Lot의 가용 포인트가 부족합니다");
        this.reserved = reserved.plus(amount);
    }

    public void confirm(Money amount) {
        Amounts.requireWithin(amount, reserved, "Lot의 예약분보다 많이 확정할 수 없습니다");
        this.reserved = reserved.minus(amount);
        this.remaining = remaining.minus(amount);
    }

    public void release(Money amount) {
        Amounts.requireWithin(amount, reserved, "Lot의 예약분보다 많이 해제할 수 없습니다");
        this.reserved = reserved.minus(amount);
    }

    public void restore(Money amount) {
        Amounts.requireWithin(amount, earnedAmount.minus(remaining), "Lot의 적립액을 넘겨 복원할 수 없습니다");
        this.remaining = remaining.plus(amount);
    }

    /** 예약되지 않은 잔액을 만료 처리한다. */
    public void expire(Money amount) {
        Amounts.requireWithin(amount, spendable(), "Lot의 가용 포인트보다 많이 만료할 수 없습니다");
        this.remaining = remaining.minus(amount);
    }

    public Money spendable() {
        return remaining.minus(reserved);
    }

    /** 만료 경계: expiresAt > now면 유효, expiresAt <= now면 만료. */
    public boolean isExpiredAt(Instant now) {
        return !expiresAt.isAfter(now);
    }

    public Long id() {
        return id;
    }

    public long memberId() {
        return memberId;
    }

    public String earnRef() {
        return earnRef;
    }

    public Money earnedAmount() {
        return earnedAmount;
    }

    public Money remaining() {
        return remaining;
    }

    public Money reserved() {
        return reserved;
    }

    public Instant expiresAt() {
        return expiresAt;
    }
}
