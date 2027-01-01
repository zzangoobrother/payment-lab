package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 확정본의 품목 한 줄. 변경되지 않는다. */
@Entity
@Table(name = "payment_quote_line")
public class PaymentQuoteLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "quote_id", nullable = false)
    private long quoteId;

    @Column(name = "item_ref", nullable = false, length = 64)
    private String itemRef;

    @Column(name = "list_amount", nullable = false)
    private Money listAmount;

    @Column(name = "product_discount", nullable = false)
    private Money productDiscount;

    @Column(name = "coupon_discount", nullable = false)
    private Money couponDiscount;

    @Column(name = "point_amount", nullable = false)
    private Money pointAmount;

    @Column(name = "card_amount", nullable = false)
    private Money cardAmount;

    protected PaymentQuoteLine() {
    }

    private PaymentQuoteLine(long quoteId, QuoteLine line) {
        this.quoteId = quoteId;
        this.itemRef = line.itemRef();
        this.listAmount = line.listAmount();
        this.productDiscount = line.productDiscount();
        this.couponDiscount = line.couponDiscount();
        this.pointAmount = line.pointAmount();
        this.cardAmount = line.cardAmount();
    }

    public static PaymentQuoteLine of(long quoteId, QuoteLine line) {
        return new PaymentQuoteLine(quoteId, line);
    }

    public Long id() {
        return id;
    }

    public String itemRef() {
        return itemRef;
    }

    public Money listAmount() {
        return listAmount;
    }

    public Money productDiscount() {
        return productDiscount;
    }

    public Money couponDiscount() {
        return couponDiscount;
    }

    public Money pointAmount() {
        return pointAmount;
    }

    public Money cardAmount() {
        return cardAmount;
    }
}
