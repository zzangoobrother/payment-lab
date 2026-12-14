package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 원장 항목. 승인 증거로 한 번 기록되며 변경되지 않는다. */
@Entity
@Table(name = "payment_entry")
public class PaymentEntry {

    static final String AUTHORIZE = "AUTHORIZE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "leg_id", nullable = false)
    private long legId;

    @Column(name = "attempt_id")
    private Long attemptId;

    @Column(nullable = false, length = 16)
    private String action;

    @Column(nullable = false)
    private Money amount;

    @Column(name = "source_ref", nullable = false, length = 128)
    private String sourceRef;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PaymentEntry() {
    }

    private PaymentEntry(long legId, Long attemptId, String action, Money amount, String sourceRef, Instant now) {
        this.legId = legId;
        this.attemptId = attemptId;
        this.action = action;
        this.amount = amount;
        this.sourceRef = sourceRef;
        this.createdAt = now;
    }

    public static PaymentEntry authorized(long legId, long attemptId, Money amount, String sourceRef,
            Instant now) {
        return new PaymentEntry(legId, attemptId, AUTHORIZE, amount, sourceRef, now);
    }

    public Long id() {
        return id;
    }

    public long legId() {
        return legId;
    }

    public Long attemptId() {
        return attemptId;
    }

    public String action() {
        return action;
    }

    public Money amount() {
        return amount;
    }

    public String sourceRef() {
        return sourceRef;
    }
}
