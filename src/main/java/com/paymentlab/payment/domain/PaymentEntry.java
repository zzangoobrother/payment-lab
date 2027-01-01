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

    /** 이 원장이 속한 취소 건. 승인, 보상 취소, 취소 건이 없던 때의 취소는 null이다. */
    @Column(name = "cancel_id")
    private Long cancelId;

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

    /** 저장된 SUCCEEDED 시도로만 만든다. sourceRef는 시도에서 파생되며 호출자가 지정할 수 없다. */
    public static PaymentEntry authorized(PaymentAttempt attempt, Instant now) {
        if (attempt.id() == null || attempt.status() != AttemptStatus.SUCCEEDED
                || !PaymentAttempt.AUTHORIZE.equals(attempt.operation())) {
            throw new IllegalStateException("저장된 SUCCEEDED 승인 Attempt만 승인 원장에 기록할 수 있습니다");
        }
        return new PaymentEntry(attempt.legId(), attempt.id(), PaymentAttempt.AUTHORIZE, attempt.amount(),
                attempt.sourceRef(), now);
    }

    /** 저장된 SUCCEEDED 취소 시도로만 만든다. 승인 시도는 거부한다. 보상 취소는 cancelId가 null이다. */
    public static PaymentEntry canceled(PaymentAttempt attempt, Long cancelId, Instant now) {
        if (attempt.id() == null || attempt.status() != AttemptStatus.SUCCEEDED
                || !PaymentAttempt.CANCEL.equals(attempt.operation())) {
            throw new IllegalStateException("저장된 SUCCEEDED 취소 Attempt만 취소 원장에 기록할 수 있습니다");
        }
        PaymentEntry entry = new PaymentEntry(attempt.legId(), attempt.id(), PaymentAttempt.CANCEL, attempt.amount(),
                attempt.sourceRef(), now);
        entry.cancelId = cancelId;
        return entry;
    }

    /** 포인트 사용(승인) 원장. 결제사 Attempt가 없어 attemptId는 null이고 sourceRef는 Leg ID에서 파생한다. */
    public static PaymentEntry pointUsed(long legId, Money amount, Instant now) {
        return point(legId, PaymentAttempt.AUTHORIZE, amount, pointUseRef(legId), now);
    }

    /** 취소 건 하나의 포인트 복원(취소) 원장. */
    public static PaymentEntry pointRestored(long legId, long cancelId, Money amount, Instant now) {
        PaymentEntry entry = point(legId, PaymentAttempt.CANCEL, amount, pointRestoreRef(legId, cancelId), now);
        entry.cancelId = cancelId;
        return entry;
    }

    /** 취소 건의 포인트 복원 원장 sourceRef. 같은 Leg의 취소가 여러 건이어도 겹치지 않는다. */
    public static String pointRestoreRef(long legId, long cancelId) {
        return "POINT:RESTORE:" + legId + ":" + cancelId;
    }

    /** 포인트 사용 원장의 sourceRef. 생성과 검증이 함께 쓴다. */
    public static String pointUseRef(long legId) {
        return "POINT:USE:" + legId;
    }

    private static PaymentEntry point(long legId, String action, Money amount, String sourceRef, Instant now) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("원장 금액은 0보다 커야 합니다");
        }
        return new PaymentEntry(legId, null, action, amount, sourceRef, now);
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

    public Long cancelId() {
        return cancelId;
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
