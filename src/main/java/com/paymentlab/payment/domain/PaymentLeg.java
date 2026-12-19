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
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("Leg 금액은 0보다 커야 합니다");
        }
        return new PaymentLeg(paymentId, method, amount);
    }

    /** Phase 1에서는 PROCESSING이고 활성 시도가 없을 때만 지정한다. 재시도 조건은 Phase 2에서 다시 정의한다. */
    public void assignActiveAttempt(long attemptId) {
        if (status != LegStatus.PROCESSING || activeAttemptId != null) {
            throw new IllegalStateException("활성 Attempt를 지정할 수 없습니다: status=" + status
                    + ", activeAttemptId=" + activeAttemptId);
        }
        this.activeAttemptId = attemptId;
    }

    public void approve() {
        requireStatus(LegStatus.APPROVED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.APPROVED;
    }

    public void fail(FailureEvidence evidence) {
        if (evidence == null) {
            throw new IllegalArgumentException("실패 확정에는 근거가 필요합니다");
        }
        requireStatus(LegStatus.FAILED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.FAILED;
    }

    /** 이미 UNKNOWN이면 상태를 유지한다(멱등). */
    public void markUnknown() {
        if (status == LegStatus.UNKNOWN) {
            return;
        }
        requireStatus(LegStatus.UNKNOWN, LegStatus.PROCESSING);
        this.status = LegStatus.UNKNOWN;
    }

    /** 취소를 시작한다. 활성 Attempt를 취소 Attempt로 바꾼다. */
    public void startCancel(long cancelAttemptId) {
        requireStatus(LegStatus.CANCELING, LegStatus.APPROVED);
        this.status = LegStatus.CANCELING;
        this.activeAttemptId = cancelAttemptId;
    }

    public void markCanceled() {
        requireStatus(LegStatus.CANCELED, LegStatus.CANCELING);
        this.status = LegStatus.CANCELED;
    }

    /** 취소가 이뤄지지 않았음이 확정되면 APPROVED로 되돌린다. 활성 Attempt는 취소 Attempt 그대로 둔다. */
    public void restoreApproved(CancelEvidence evidence) {
        if (evidence == null) {
            throw new IllegalArgumentException("취소 복원에는 근거가 필요합니다");
        }
        requireStatus(LegStatus.APPROVED, LegStatus.CANCELING);
        this.status = LegStatus.APPROVED;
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
