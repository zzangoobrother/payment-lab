package com.paymentlab.payment.domain;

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
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제 한 건. 주문 전체 금액에 대한 결제 시도의 최상위 단위다. */
@Entity
@Table(name = "payment")
public class Payment {

    private static final String KRW = "KRW";
    private static final int MAX_CARD_GROUP_LENGTH = 16;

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

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 3)
    private String currency;

    @Column(name = "card_group", nullable = false, length = 16)
    private String cardGroup;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private PaymentStatus status;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {
    }

    private Payment(String orderRef, Channel channel, long memberId, Money amount, String cardGroup,
            Instant now) {
        this.orderRef = orderRef;
        this.channel = channel;
        this.memberId = memberId;
        this.amount = amount;
        this.currency = KRW;
        this.cardGroup = cardGroup;
        this.status = PaymentStatus.PROCESSING;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** 불변식 I-01(Leg 금액 합 = Payment 금액, 모두 양수)을 검사한 뒤 PROCESSING으로 시작한다. */
    public static Payment start(String orderRef, Channel channel, long memberId, Money amount,
            List<LegSpec> legs, String cardGroup, Instant now) {
        if (legs == null || legs.isEmpty()) {
            throw amountMismatch("Leg가 비어 있습니다");
        }
        if (amount == null || !amount.isPositive()) {
            throw amountMismatch("결제 금액은 0보다 커야 합니다");
        }
        if (cardGroup == null || cardGroup.isBlank() || cardGroup.length() > MAX_CARD_GROUP_LENGTH) {
            throw new IllegalArgumentException("카드 그룹은 공백 아닌 " + MAX_CARD_GROUP_LENGTH + "자 이하여야 합니다");
        }
        for (LegSpec leg : legs) {
            if (leg == null || leg.amount() == null || !leg.amount().isPositive()) {
                throw amountMismatch("Leg 금액은 0보다 커야 합니다");
            }
        }
        Money legSum;
        try {
            legSum = Money.sum(legs.stream().map(LegSpec::amount).toList());
        } catch (ArithmeticException e) {
            throw amountMismatch("Leg 금액 합계가 표현 범위를 넘습니다");
        }
        if (!legSum.equals(amount)) {
            throw amountMismatch("Leg 금액 합계가 결제 금액과 다릅니다");
        }
        return new Payment(orderRef, channel, memberId, amount, cardGroup, now);
    }

    private static PaymentException amountMismatch(String message) {
        return new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, message);
    }

    /**
     * 불변식 I-02(단일 CARD 기준)를 검사한 뒤 PAID로 전이한다.
     * 위반하면 예외를 던져 호출 측 트랜잭션 전체가 롤백되게 한다.
     */
    public void markPaid(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry, Instant now) {
        requireTransition(Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN), PaymentStatus.PAID);
        requireLedgerEvidence(leg, attempt, entry, LegStatus.APPROVED, PaymentAttempt.AUTHORIZE,
                "승인 근거 불일치(I-02): ");
        this.status = PaymentStatus.PAID;
        this.updatedAt = now;
    }

    public void startCancel(Instant now) {
        requireTransition(Set.of(PaymentStatus.PAID), PaymentStatus.CANCELING);
        this.status = PaymentStatus.CANCELING;
        this.updatedAt = now;
    }

    /** 전액 취소 근거를 검사한 뒤 CANCELED로 전이한다. 하나라도 어긋나면 상태를 바꾸지 않는다. */
    public void markCanceled(PaymentLeg leg, PaymentAttempt cancelAttempt, PaymentEntry cancelEntry, Instant now) {
        requireTransition(Set.of(PaymentStatus.CANCELING), PaymentStatus.CANCELED);
        requireLedgerEvidence(leg, cancelAttempt, cancelEntry, LegStatus.CANCELED, PaymentAttempt.CANCEL,
                "취소 근거 불일치(I-03): ");
        this.status = PaymentStatus.CANCELED;
        this.updatedAt = now;
    }

    /** 취소가 이뤄지지 않았음이 확정되면 PAID로 되돌린다. */
    public void restorePaid(CancelEvidence evidence, Instant now) {
        if (evidence == null) {
            throw new IllegalArgumentException("취소 복원에는 근거가 필요합니다");
        }
        requireTransition(Set.of(PaymentStatus.CANCELING), PaymentStatus.PAID);
        this.status = PaymentStatus.PAID;
        this.updatedAt = now;
    }

    public void markFailed(FailureEvidence evidence, Instant now) {
        if (evidence == null) {
            throw new IllegalArgumentException("실패 확정에는 근거가 필요합니다");
        }
        requireTransition(Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN), PaymentStatus.FAILED);
        this.status = PaymentStatus.FAILED;
        this.updatedAt = now;
    }

    /** 이미 UNKNOWN이면 상태와 갱신 시각을 그대로 둔다(멱등). */
    public void markUnknown(Instant now) {
        if (status == PaymentStatus.UNKNOWN) {
            return;
        }
        requireTransition(Set.of(PaymentStatus.PROCESSING), PaymentStatus.UNKNOWN);
        this.status = PaymentStatus.UNKNOWN;
        this.updatedAt = now;
    }

    /**
     * 승인·취소 확정이 공유하는 근거 검사. 검사 순서와 메시지는 호출 종류와 무관하게 같다.
     * operation은 Attempt의 operation과 Entry의 action이 모두 같아야 하는 값이다(AUTHORIZE 또는 CANCEL).
     */
    private void requireLedgerEvidence(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry,
            LegStatus expectedLegStatus, String operation, String prefix) {
        requireEvidence(sameId(leg.paymentId(), id), "Leg가 이 Payment 소속이 아닙니다", prefix);
        requireEvidence(leg.status() == expectedLegStatus, "Leg가 " + expectedLegStatus + "가 아닙니다", prefix);
        requireEvidence(sameId(leg.activeAttemptId(), attempt.id()), "활성 Attempt가 일치하지 않습니다", prefix);
        requireEvidence(sameId(attempt.legId(), leg.id()), "Attempt가 이 Leg 소속이 아닙니다", prefix);
        requireEvidence(attempt.status() == AttemptStatus.SUCCEEDED, "Attempt가 SUCCEEDED가 아닙니다", prefix);
        requireEvidence(operation.equals(attempt.operation()), operation + " Attempt가 아닙니다", prefix);
        requireEvidence(operation.equals(entry.action()), operation + " Entry가 아닙니다", prefix);
        requireEvidence(sameId(entry.legId(), leg.id()), "Entry의 Leg가 일치하지 않습니다", prefix);
        requireEvidence(sameId(entry.attemptId(), attempt.id()), "Entry의 Attempt가 일치하지 않습니다", prefix);
        requireEvidence(entry.sourceRef().equals(attempt.sourceRef()), "Entry의 sourceRef가 Attempt와 다릅니다", prefix);
        requireEvidence(amount.equals(leg.amount()) && amount.equals(attempt.amount())
                && amount.equals(entry.amount()), "Payment·Leg·Attempt·Entry 금액이 모두 같지 않습니다", prefix);
    }

    private void requireTransition(Set<PaymentStatus> allowedFrom, PaymentStatus to) {
        if (!allowedFrom.contains(status)) {
            throw new IllegalStateException("Payment 상태 전이 불가: " + status + " -> " + to);
        }
    }

    private static void requireEvidence(boolean condition, String message, String prefix) {
        if (!condition) {
            throw new IllegalStateException(prefix + message);
        }
    }

    /** 두 ID가 모두 존재하고 같을 때만 true. null은 절대 일치로 취급하지 않는다. */
    private static boolean sameId(Long a, Long b) {
        return a != null && a.equals(b);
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

    public String currency() {
        return currency;
    }

    public String cardGroup() {
        return cardGroup;
    }

    public PaymentStatus status() {
        return status;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
