package com.paymentlab.payment.domain;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제 수단별 한 줄. Phase 1에서는 CARD 하나만 쓴다. */
@Entity
@Table(name = "payment_leg")
public class PaymentLeg {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private Long paymentId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private PaymentMethod method;

    @Column(nullable = false)
    private Money amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private LegStatus status;

    @Column(name = "active_attempt_id")
    private Long activeAttemptId;

    @Version
    private long version;

    protected PaymentLeg() {
    }

    private PaymentLeg(long paymentId, PaymentMethod method, Money amount) {
        this.paymentId = paymentId;
        this.method = method;
        this.amount = amount;
        this.status = LegStatus.PROCESSING;
    }

    public static PaymentLeg start(long paymentId, PaymentMethod method, Money amount) {
        return new PaymentLeg(paymentId, method, amount);
    }

    public void assignActiveAttempt(long attemptId) {
        this.activeAttemptId = attemptId;
    }

    public void approve() {
        requireStatus(LegStatus.APPROVED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.APPROVED;
    }

    public void fail() {
        requireStatus(LegStatus.FAILED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.FAILED;
    }

    public void markUnknown() {
        requireStatus(LegStatus.UNKNOWN, LegStatus.PROCESSING);
        this.status = LegStatus.UNKNOWN;
    }

    private void requireStatus(LegStatus to, LegStatus... allowedFrom) {
        for (LegStatus allowed : allowedFrom) {
            if (status == allowed) {
                return;
            }
        }
        throw new IllegalStateException("Leg 상태 전이 불가: " + status + " -> " + to);
    }

    public Long id() {
        return id;
    }

    public Long paymentId() {
        return paymentId;
    }

    public PaymentMethod method() {
        return method;
    }

    public Money amount() {
        return amount;
    }

    public LegStatus status() {
        return status;
    }

    public Long activeAttemptId() {
        return activeAttemptId;
    }
}
