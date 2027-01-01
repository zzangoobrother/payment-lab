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

/**
 * 결제 수단별 한 줄. POINT Leg는 Attempt가 없어 PROCESSING → APPROVED | FAILED, APPROVED → CANCELED만 거치며
 * UNKNOWN·CANCELING이 되지 않는다. 일부만 취소하면 APPROVED에 남는다.
 */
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

    /** 지금까지 취소가 확정된 누적액. 0 이상 {@code amount} 이하다(chk_payment_leg_canceled_amount). */
    @Column(name = "canceled_amount", nullable = false)
    private Money canceledAmount = Money.ZERO;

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
        requireMethod(PaymentMethod.CARD);
        if (status != LegStatus.PROCESSING || activeAttemptId != null) {
            throw new IllegalStateException("활성 Attempt를 지정할 수 없습니다: status=" + status
                    + ", activeAttemptId=" + activeAttemptId);
        }
        this.activeAttemptId = attemptId;
    }

    /**
     * 우회 전용 활성 시도 교체. 앞 시도가 결제사에 전달되지 않았음이 확정된 경우에만 다음 시도로 바꾼다.
     * 하나라도 어긋나면 아무것도 바꾸지 않고 거부한다. 최초 지정은 {@link #assignActiveAttempt}를 쓴다.
     */
    public void switchActiveAttemptForFailover(PaymentAttempt previous, PaymentAttempt next) {
        if (previous == null || next == null) {
            throw new IllegalArgumentException("우회 교체에는 앞·뒤 Attempt가 모두 필요합니다");
        }
        requireMethod(PaymentMethod.CARD);
        if (status != LegStatus.PROCESSING) {
            throw new IllegalStateException("우회할 수 없는 Leg 상태: " + status);
        }
        if (previous.id() == null || !previous.id().equals(activeAttemptId)) {
            throw new IllegalStateException("앞 Attempt가 활성 Attempt가 아닙니다: activeAttemptId=" + activeAttemptId);
        }
        if (id == null || previous.legId() != id || next.legId() != id) {
            throw new IllegalStateException("이 Leg 소속이 아닌 Attempt가 있습니다: legId=" + id);
        }
        if (!PaymentAttempt.AUTHORIZE.equals(previous.operation())
                || !PaymentAttempt.AUTHORIZE.equals(next.operation())) {
            throw new IllegalStateException("승인 Attempt만 우회할 수 있습니다");
        }
        NotSentReason reason = previous.notSentReason();
        if (previous.status() != AttemptStatus.NOT_SENT || reason == null
                || reason == NotSentReason.CONFIRMED_NOT_PROCESSED) {
            throw new IllegalStateException("앞 Attempt가 우회 가능한 미전송 상태가 아닙니다: " + previous.status()
                    + ", reason=" + reason);
        }
        if (next.status() != AttemptStatus.SENDING || next.id() == null) {
            throw new IllegalStateException("다음 Attempt가 SENDING이 아닙니다: " + next.status());
        }
        this.activeAttemptId = next.id();
    }

    /** 카드 승인 확정. POINT Leg는 {@link #approvePoint}를 쓴다. */
    public void approve() {
        requireMethod(PaymentMethod.CARD);
        requireStatus(LegStatus.APPROVED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.APPROVED;
    }

    public void fail(FailureEvidence evidence) {
        if (evidence == null) {
            throw new IllegalArgumentException("실패 확정에는 근거가 필요합니다");
        }
        if (evidence == FailureEvidence.COMPENSATED) {
            throw new IllegalStateException("COMPENSATED는 Leg 실패 근거가 아닙니다");
        }
        if (evidence == FailureEvidence.POINT_CONFIRMATION_FAILED) {
            requireMethod(PaymentMethod.POINT);
        }
        requireStatus(LegStatus.FAILED, LegStatus.PROCESSING, LegStatus.UNKNOWN);
        this.status = LegStatus.FAILED;
    }

    /** 이미 UNKNOWN이면 상태를 유지한다(멱등). */
    public void markUnknown() {
        requireMethod(PaymentMethod.CARD);
        if (status == LegStatus.UNKNOWN) {
            return;
        }
        requireStatus(LegStatus.UNKNOWN, LegStatus.PROCESSING);
        this.status = LegStatus.UNKNOWN;
    }

    /** 취소를 시작한다. 활성 Attempt를 취소 Attempt로 바꾼다. */
    public void startCancel(long cancelAttemptId) {
        requireMethod(PaymentMethod.CARD);
        requireStatus(LegStatus.CANCELING, LegStatus.APPROVED);
        this.status = LegStatus.CANCELING;
        this.activeAttemptId = cancelAttemptId;
    }

    /** 보상 취소의 확정. 카드 전액을 취소한다. 고객 취소는 {@link #completeCancel}을 쓴다. */
    public void markCanceled() {
        requireStatus(LegStatus.CANCELED, LegStatus.CANCELING);
        this.status = LegStatus.CANCELED;
        this.canceledAmount = amount;
    }

    /** 카드 취소 건의 확정. 누적액이 Leg 금액에 닿으면 CANCELED, 아니면 APPROVED로 돌아간다. */
    public void completeCancel(Money share) {
        requireMethod(PaymentMethod.CARD);
        requireStatus(LegStatus.CANCELED, LegStatus.CANCELING);
        accumulateCanceled(share);
    }

    /** 포인트 복원. 결제사 호출이 없어 APPROVED에서 바로 APPROVED(일부) 또는 CANCELED(전액)가 된다. */
    public void cancelPoint(Money share) {
        requireMethod(PaymentMethod.POINT);
        requireStatus(LegStatus.CANCELED, LegStatus.APPROVED);
        accumulateCanceled(share);
    }

    /** 누적액이 Leg 금액을 넘으면 아무것도 바꾸지 않고 거부한다. */
    private void accumulateCanceled(Money share) {
        if (share == null || !share.isPositive()) {
            throw new IllegalArgumentException("취소 몫은 0보다 커야 합니다");
        }
        if (share.isGreaterThan(amount.minus(canceledAmount))) {
            throw new IllegalStateException("Leg 금액을 넘겨 취소할 수 없습니다: legId=" + id);
        }
        this.canceledAmount = canceledAmount.plus(share);
        this.status = canceledAmount.equals(amount) ? LegStatus.CANCELED : LegStatus.APPROVED;
    }

    /** 취소가 이뤄지지 않았음이 확정되면 APPROVED로 되돌린다. 활성 Attempt는 취소 Attempt 그대로 둔다. */
    public void restoreApproved(CancelEvidence evidence) {
        if (evidence == null) {
            throw new IllegalArgumentException("취소 복원에는 근거가 필요합니다");
        }
        requireStatus(LegStatus.APPROVED, LegStatus.CANCELING);
        this.status = LegStatus.APPROVED;
    }

    /** 포인트 확정. 결제사 호출이 없어 PROCESSING에서 바로 APPROVED가 된다. */
    public void approvePoint() {
        requireMethod(PaymentMethod.POINT);
        requireStatus(LegStatus.APPROVED, LegStatus.PROCESSING);
        this.status = LegStatus.APPROVED;
    }

    /**
     * 보상 취소 전용 활성 시도 교체. 앞 보상 취소가 처리되지 않았음이 확정된 경우에만 새 취소 시도로 바꾼다.
     * 하나라도 어긋나면 아무것도 바꾸지 않고 거부한다.
     */
    public void switchActiveAttemptForCompensation(PaymentAttempt previous, PaymentAttempt next) {
        if (previous == null || next == null) {
            throw new IllegalArgumentException("보상 교체에는 앞·뒤 Attempt가 모두 필요합니다");
        }
        requireMethod(PaymentMethod.CARD);
        if (status != LegStatus.CANCELING) {
            throw new IllegalStateException("보상 시도를 교체할 수 없는 Leg 상태: " + status);
        }
        if (previous.id() == null || !previous.id().equals(activeAttemptId)) {
            throw new IllegalStateException("앞 Attempt가 활성 Attempt가 아닙니다: activeAttemptId=" + activeAttemptId);
        }
        if (id == null || previous.legId() != id || next.legId() != id) {
            throw new IllegalStateException("이 Leg 소속이 아닌 Attempt가 있습니다: legId=" + id);
        }
        if (!PaymentAttempt.CANCEL.equals(previous.operation()) || !PaymentAttempt.CANCEL.equals(next.operation())) {
            throw new IllegalStateException("취소 Attempt만 보상 교체할 수 있습니다");
        }
        if (previous.status() != AttemptStatus.NOT_SENT
                || previous.notSentReason() != NotSentReason.CONFIRMED_NOT_PROCESSED) {
            throw new IllegalStateException("앞 Attempt가 확정 미처리 상태가 아닙니다: " + previous.status()
                    + ", reason=" + previous.notSentReason());
        }
        if (next.status() != AttemptStatus.SENDING || next.id() == null) {
            throw new IllegalStateException("다음 Attempt가 SENDING이 아닙니다: " + next.status());
        }
        this.activeAttemptId = next.id();
    }

    private void requireMethod(PaymentMethod expected) {
        if (method != expected) {
            throw new IllegalStateException(expected + " Leg에서만 할 수 있습니다: " + method);
        }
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

    public Money canceledAmount() {
        return canceledAmount;
    }

    public LegStatus status() {
        return status;
    }

    public Long activeAttemptId() {
        return activeAttemptId;
    }
}
