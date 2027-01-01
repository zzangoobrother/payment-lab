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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 고객 취소 한 건. 카드 몫과 포인트 몫은 시작할 때 정하고 바꾸지 않는다. 결제당 진행 중인 취소는 하나다
 * (uk_payment_cancel_open). Payment 잠금 아래에서만 바꾼다. 보상 취소는 취소 건을 만들지 않는다.
 */
@Entity
@Table(name = "payment_cancel")
public class PaymentCancel {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private long paymentId;

    @Column(name = "card_amount", nullable = false)
    private Money cardAmount;

    @Column(name = "point_amount", nullable = false)
    private Money pointAmount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private CancelStatus status;

    /** 카드 몫의 취소 시도. 카드 몫이 0이면 null이다. */
    @Column(name = "attempt_id")
    private Long attemptId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected PaymentCancel() {
    }

    private PaymentCancel(long paymentId, Money card, Money point, Long attemptId, Instant now) {
        this.paymentId = paymentId;
        this.cardAmount = card;
        this.pointAmount = point;
        this.attemptId = attemptId;
        this.status = CancelStatus.IN_PROGRESS;
        this.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    public static PaymentCancel start(long paymentId, Money card, Money point, Long attemptId, Instant now) {
        if (card == null || point == null || !(card.isPositive() || point.isPositive())) {
            throw new IllegalArgumentException("취소 금액의 합은 0보다 커야 합니다");
        }
        return new PaymentCancel(paymentId, card, point, attemptId, now);
    }

    public void complete(Instant now) {
        close(CancelStatus.COMPLETED, now);
    }

    public void reject(Instant now) {
        close(CancelStatus.REJECTED, now);
    }

    public void markNotProcessed(Instant now) {
        close(CancelStatus.NOT_PROCESSED, now);
    }

    private void close(CancelStatus to, Instant now) {
        if (status != CancelStatus.IN_PROGRESS) {
            throw new IllegalStateException("취소 건 상태 전이 불가: " + status + " -> " + to);
        }
        this.status = to;
        this.completedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    public Long id() {
        return id;
    }

    public long paymentId() {
        return paymentId;
    }

    public Money cardAmount() {
        return cardAmount;
    }

    public Money pointAmount() {
        return pointAmount;
    }

    public CancelStatus status() {
        return status;
    }
}
