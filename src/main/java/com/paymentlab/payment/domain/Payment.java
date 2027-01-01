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
import java.util.HashSet;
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

    /** 결제를 시작할 때 주문에서 복사한 등록 식별자. 값이 있는 결제만 주문 서비스에 이벤트를 보낸다. */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "order_registration_id", length = 36, updatable = false)
    private String orderRegistrationId;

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

    /** 등록되지 않은 주문의 결제를 시작한다. */
    public static Payment start(String orderRef, Channel channel, long memberId, Money amount,
            List<LegSpec> legs, String cardGroup, Instant now) {
        return start(orderRef, channel, memberId, amount, legs, cardGroup, null, now);
    }

    /** 불변식 I-01(Leg 금액 합 = Payment 금액, 모두 양수)을 검사한 뒤 PROCESSING으로 시작한다. */
    public static Payment start(String orderRef, Channel channel, long memberId, Money amount,
            List<LegSpec> legs, String cardGroup, String orderRegistrationId, Instant now) {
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
        Payment payment = new Payment(orderRef, channel, memberId, amount, cardGroup, now);
        payment.orderRegistrationId = orderRegistrationId;
        return payment;
    }

    private static PaymentException amountMismatch(String message) {
        return new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, message);
    }

    /**
     * 불변식 I-02(모든 Leg의 순승인 합계 = 결제 금액)를 검사한 뒤 PAID로 전이한다.
     * 위반하면 상태를 바꾸지 않고 예외를 던져 호출 측 트랜잭션 전체가 롤백되게 한다.
     * 카드 Attempt와 원장의 일치는 {@link CardLedgerEvidence}가 따로 검사하고,
     * Attempt가 없는 POINT 원장의 참조는 여기서 검사한다.
     */
    public void markPaid(List<LegLedger> ledgers, Instant now) {
        requireTransition(Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN), PaymentStatus.PAID);
        String prefix = CardLedgerEvidence.APPROVAL_PREFIX;
        requireLegLedgers(ledgers, LegStatus.APPROVED, prefix);
        for (LegLedger ledger : ledgers) {
            requireEvidence(ledger.cancellation() == null, "승인 확정에 취소 원장이 있습니다", prefix);
        }
        this.status = PaymentStatus.PAID;
        this.updatedAt = now;
    }

    public void startCancel(Instant now) {
        requireTransition(Set.of(PaymentStatus.PAID), PaymentStatus.CANCELING);
        this.status = PaymentStatus.CANCELING;
        this.updatedAt = now;
    }

    /**
     * 취소 건 하나의 확정 근거(I-03)를 검사한 뒤, 모든 Leg가 전액 취소됐으면 CANCELED, 아니면 PAID로 전이한다.
     * Leg마다 상태가 다를 수 있다. 하나라도 어긋나면 상태를 바꾸지 않고 예외를 던져 호출 측 트랜잭션 전체가
     * 롤백되게 한다.
     */
    public void completeCancel(long cancelId, List<CancelLedger> ledgers, Instant now) {
        requireTransition(Set.of(PaymentStatus.CANCELING), PaymentStatus.PAID);
        String prefix = CardLedgerEvidence.CANCEL_PREFIX;
        requireEvidence(ledgers != null && !ledgers.isEmpty(), "Leg 근거가 없습니다", prefix);
        Set<Long> legIds = new HashSet<>();
        for (CancelLedger ledger : ledgers) {
            requireAuthorization(ledger.leg(), ledger.authorization(), legIds, prefix);
            requireCancelOfLeg(cancelId, ledger, prefix);
        }
        requireLegSum(ledgers.stream().map(CancelLedger::leg).toList(), prefix);
        boolean allCanceled = ledgers.stream().allMatch(ledger -> ledger.leg().status() == LegStatus.CANCELED);
        this.status = allCanceled ? PaymentStatus.CANCELED : PaymentStatus.PAID;
        this.updatedAt = now;
    }

    private static void requireCancelOfLeg(long cancelId, CancelLedger ledger, String prefix) {
        PaymentLeg leg = ledger.leg();
        PaymentEntry cancellation = ledger.cancellation();
        Money canceled = leg.canceledAmount();
        if (ledger.share().isPositive()) {
            requireEvidence(cancellation != null, "취소 원장이 없습니다", prefix);
            requireEvidence(PaymentAttempt.CANCEL.equals(cancellation.action()), "CANCEL Entry가 아닙니다", prefix);
            requireEvidence(sameId(cancellation.legId(), leg.id()), "Entry의 Leg가 일치하지 않습니다", prefix);
            requireEvidence(sameId(cancellation.cancelId(), cancelId), "Entry의 취소 건이 일치하지 않습니다", prefix);
            requireEvidence(cancellation.amount().equals(ledger.share()), "취소 금액이 이번 몫과 다릅니다", prefix);
            if (leg.method() == PaymentMethod.POINT) {
                requirePointReference(cancellation, PaymentEntry.pointRestoreRef(leg.id(), cancelId), prefix);
            }
        } else {
            requireEvidence(cancellation == null, "몫이 0인 Leg에 이번 취소 원장이 있습니다", prefix);
            requireEvidence(leg.status() == ledger.statusBefore(), "몫이 0인 Leg의 상태가 바뀌었습니다", prefix);
        }
        // 누적액은 음수가 아니므로 빼도 long 범위를 넘지 않는다
        requireEvidence(canceled.value() - ledger.canceledBefore().value() == ledger.share().value(),
                "누적 취소액의 증가가 이번 몫과 다릅니다", prefix);
        requireEvidence(canceled.equals(ledger.canceledTotal()), "누적 취소액이 취소 원장의 합과 다릅니다", prefix);
        requireEvidence(!canceled.isGreaterThan(ledger.authorization().amount()),
                "누적 취소액이 승인 금액을 넘습니다", prefix);
        LegStatus expected = canceled.equals(ledger.authorization().amount()) ? LegStatus.CANCELED
                : LegStatus.APPROVED;
        requireEvidence(leg.status() == expected, "Leg가 " + expected + "가 아닙니다", prefix);
    }

    /** 카드 승인 후 포인트를 확정할 수 없어 보상 취소를 시작한다. */
    public void startRecovering(Instant now) {
        requireTransition(Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN), PaymentStatus.RECOVERING);
        this.status = PaymentStatus.RECOVERING;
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
        // default를 두지 않는다. 근거가 추가되면 허용 상태를 정하지 않고는 컴파일되지 않아야 한다
        Set<PaymentStatus> allowedFrom = switch (evidence) {
            case GATEWAY_DECLINED, CONFIRMED_NOT_PROCESSED, ALL_ROUTES_NOT_SENT ->
                    Set.of(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN);
            // RECOVERING은 보상 취소 확정으로만 실패하고, COMPENSATED는 다른 상태에서 쓸 수 없다
            case COMPENSATED -> Set.of(PaymentStatus.RECOVERING);
            // 카드 승인이 남은 결제가 FAILED가 되면 같은 주문의 새 결제가 열린다
            case POINT_CONFIRMATION_FAILED ->
                    throw new IllegalStateException("POINT_CONFIRMATION_FAILED는 POINT Leg 실패 근거입니다");
        };
        requireTransition(allowedFrom, PaymentStatus.FAILED);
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
     * 승인 확정의 Leg별 검사. Leg 중복 없음, 소속, 상태, 승인 원장과 금액, 총액을 본다.
     * 모든 Leg 금액이 양수라서 Leg를 빠뜨리면 총액 검사에서 드러난다.
     */
    private void requireLegLedgers(List<LegLedger> ledgers, LegStatus expectedLegStatus, String prefix) {
        requireEvidence(ledgers != null && !ledgers.isEmpty(), "Leg 근거가 없습니다", prefix);
        Set<Long> legIds = new HashSet<>();
        for (LegLedger ledger : ledgers) {
            requireAuthorization(ledger.leg(), ledger.authorization(), legIds, prefix);
            requireEvidence(ledger.leg().status() == expectedLegStatus, "Leg가 " + expectedLegStatus + "가 아닙니다",
                    prefix);
        }
        requireLegSum(ledgers.stream().map(LegLedger::leg).toList(), prefix);
    }

    /** Leg 중복 없음, 소속, 승인 원장과 금액. */
    private void requireAuthorization(PaymentLeg leg, PaymentEntry authorization, Set<Long> legIds, String prefix) {
        requireEvidence(leg.id() != null && legIds.add(leg.id()), "Leg ID가 없거나 중복됩니다", prefix);
        requireEvidence(sameId(leg.paymentId(), id), "Leg가 이 Payment 소속이 아닙니다", prefix);
        requireEvidence(authorization != null, "승인 원장이 없습니다", prefix);
        requireEvidence(PaymentAttempt.AUTHORIZE.equals(authorization.action()), "AUTHORIZE Entry가 아닙니다", prefix);
        requireEvidence(sameId(authorization.legId(), leg.id()), "Entry의 Leg가 일치하지 않습니다", prefix);
        requireEvidence(authorization.amount().equals(leg.amount()), "Leg·Entry 금액이 같지 않습니다", prefix);
        if (leg.method() == PaymentMethod.POINT) {
            requirePointReference(authorization, PaymentEntry.pointUseRef(leg.id()), prefix);
        }
    }

    private void requireLegSum(List<PaymentLeg> legs, String prefix) {
        Money legSum;
        try {
            legSum = Money.sum(legs.stream().map(PaymentLeg::amount).toList());
        } catch (ArithmeticException e) {
            throw new IllegalStateException(prefix + "Leg 금액 합계가 표현 범위를 넘습니다", e);
        }
        requireEvidence(legSum.equals(amount), "Leg 금액 합계가 결제 금액과 다릅니다", prefix);
    }

    /** POINT 원장은 결제사 Attempt가 없고, sourceRef가 해당 Leg에서 파생된 값이어야 한다. */
    private static void requirePointReference(PaymentEntry entry, String expectedSourceRef, String prefix) {
        requireEvidence(entry.attemptId() == null, "POINT 원장에 Attempt가 연결돼 있습니다", prefix);
        requireEvidence(expectedSourceRef.equals(entry.sourceRef()), "POINT 원장의 sourceRef가 다릅니다", prefix);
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

    /** 등록되지 않은 주문의 결제면 NULL. */
    public String orderRegistrationId() {
        return orderRegistrationId;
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
