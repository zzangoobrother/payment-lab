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

    @Column(name = "active_payment_id")
    private Long activePaymentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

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
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("주문 금액은 0보다 커야 합니다");
        }
        return new OrderStub(orderRef, channel, memberId, amount, now);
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

    public Long activePaymentId() {
        return activePaymentId;
    }
}
