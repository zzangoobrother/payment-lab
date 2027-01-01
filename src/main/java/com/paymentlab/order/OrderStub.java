package com.paymentlab.order;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 주문 금액의 원천 역할을 하는 Stub. 활성 결제 ID를 들고 있다. */
@Entity
@Table(name = "orders")
public class OrderStub {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_ref", nullable = false, length = 64)
    private String orderRef;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private Channel channel;

    @Column(name = "member_id", nullable = false)
    private long memberId;

    @Column(nullable = false)
    private Money amount;

    /** 품목에 나눠 적용하는 주문 쿠폰 할인. amount는 이 금액을 이미 뺀 값이다. */
    @Column(name = "coupon_discount", nullable = false)
    private Money couponDiscount = Money.ZERO;

    @Column(name = "active_payment_id")
    private Long activePaymentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** 주문 서비스가 등록한 주문의 식별자. SQL로 넣은 주문은 NULL이다. */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "registration_id", length = 36, updatable = false)
    private String registrationId;

    protected OrderStub() {
    }

    private OrderStub(String orderRef, Channel channel, long memberId, Money amount, Instant now) {
        this.orderRef = orderRef;
        this.channel = channel;
        this.memberId = memberId;
        this.amount = amount;
        this.createdAt = now;
    }

    public static OrderStub of(String orderRef, Channel channel, long memberId, Money amount, Instant now) {
        return of(orderRef, channel, memberId, amount, Money.ZERO, now);
    }

    /** 쿠폰이 적용된 주문. */
    public static OrderStub of(String orderRef, Channel channel, long memberId, Money amount, Money couponDiscount,
            Instant now) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("주문 금액은 0보다 커야 합니다");
        }
        OrderStub order = new OrderStub(orderRef, channel, memberId, amount, now);
        order.couponDiscount = couponDiscount;
        return order;
    }

    /** 주문 서비스가 등록하는 주문. */
    static OrderStub registered(String orderRef, Channel channel, long memberId, Money amount, Money couponDiscount,
            String registrationId, Instant now) {
        OrderStub order = of(orderRef, channel, memberId, amount, couponDiscount, now);
        order.registrationId = registrationId;
        return order;
    }

    public void assignActivePayment(long paymentId) {
        this.activePaymentId = paymentId;
    }

    public Long id() {
        return id;
    }

    public String orderRef() {
        return orderRef;
    }

    public Channel channel() {
        return channel;
    }

    public long memberId() {
        return memberId;
    }

    public Money amount() {
        return amount;
    }

    public Money couponDiscount() {
        return couponDiscount;
    }

    public Long activePaymentId() {
        return activePaymentId;
    }

    /** 등록하지 않은 주문이면 NULL. */
    public String registrationId() {
        return registrationId;
    }
}
