package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * 회원의 포인트 잔액 합계. 원장 기록과 같은 트랜잭션에서만 바꾼다.
 * 같은 회원의 Lot 변경은 모두 이 행의 잠금을 먼저 쥔다.
 */
@Entity
@Table(name = "point_account")
public class PointAccount {

    @Id
    @Column(name = "member_id")
    private Long memberId;

    @Column(nullable = false)
    private Money balance;

    @Column(nullable = false)
    private Money reserved;

    /** ID를 직접 지정하므로, save가 신규 여부를 판단할 수 있게 래퍼 타입을 쓴다. */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PointAccount() {
    }

    private PointAccount(long memberId, Instant now) {
        this.memberId = memberId;
        this.balance = Money.ZERO;
        this.reserved = Money.ZERO;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static PointAccount open(long memberId, Instant now) {
        return new PointAccount(memberId, now.truncatedTo(ChronoUnit.MICROS));
    }

    public void reserve(Money amount, Instant now) {
        Amounts.requireWithin(amount, available(), "사용 가능 포인트가 부족합니다");
        this.reserved = reserved.plus(amount);
        touch(now);
    }

    /** 예약을 확정한다. reserved와 balance가 함께 줄어든다. */
    public void confirm(Money amount, Instant now) {
        Amounts.requireWithin(amount, reserved, "예약된 포인트보다 많이 확정할 수 없습니다");
        this.reserved = reserved.minus(amount);
        this.balance = balance.minus(amount);
        touch(now);
    }

    public void release(Money amount, Instant now) {
        Amounts.requireWithin(amount, reserved, "예약된 포인트보다 많이 해제할 수 없습니다");
        this.reserved = reserved.minus(amount);
        touch(now);
    }

    /** 적립해도 잔액이 long 범위를 넘지 않는지. 오버플로를 피하려고 남은 여유분과 비교한다. */
    public boolean canCredit(Money amount) {
        return amount.value() <= Long.MAX_VALUE - balance.value();
    }

    public void credit(Money amount, Instant now) {
        this.balance = balance.plus(Amounts.requirePositive(amount));
        touch(now);
    }

    public void debit(Money amount, Instant now) {
        Amounts.requireWithin(amount, available(), "예약분을 제외한 잔액보다 많이 차감할 수 없습니다");
        this.balance = balance.minus(amount);
        touch(now);
    }

    /** 검사를 통과해 값이 바뀐 뒤에만 부른다. */
    private void touch(Instant now) {
        this.updatedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    public long memberId() {
        return memberId;
    }

    public Money balance() {
        return balance;
    }

    public Money reserved() {
        return reserved;
    }

    public Money available() {
        return balance.minus(reserved);
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
