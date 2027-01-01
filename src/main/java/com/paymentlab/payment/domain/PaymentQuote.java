package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 결제 시점의 금액 확정본. 결제당 하나이며 변경되지 않는다(설계 5.2). */
@Entity
@Table(name = "payment_quote")
public class PaymentQuote {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private long paymentId;

    @Column(name = "coupon_discount", nullable = false)
    private Money couponDiscount;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PaymentQuote() {
    }

    private PaymentQuote(long paymentId, Money couponDiscount, Instant now) {
        this.paymentId = paymentId;
        this.couponDiscount = couponDiscount;
        this.createdAt = now;
    }

    public static PaymentQuote of(long paymentId, Money couponDiscount, Instant now) {
        return new PaymentQuote(paymentId, couponDiscount, now);
    }

    public Long id() {
        return id;
    }
}
