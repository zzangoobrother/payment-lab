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
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제사로 보내는 승인 시도 한 건. SENDING 동안만 lease를 가진다. */
@Entity
@Table(name = "payment_attempt")
public class PaymentAttempt {

    static final String AUTHORIZE = "AUTHORIZE";

    private static final int MAX_EXT_TX_ID_LENGTH = 64;

    /** 프로젝트 선택값: SENDING lease 길이. */
    static final Duration SENDING_LEASE = Duration.ofSeconds(10);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "leg_id", nullable = false)
    private long legId;

    @Column(nullable = false, length = 16)
    private String operation;

    @Column(name = "attempt_no", nullable = false)
    private int attemptNo;

    @Column(nullable = false, length = 16)
    private String provider;

    @Column(name = "merchant_request_id", nullable = false, length = 64)
    private String merchantRequestId;

    @Column(name = "ext_tx_id", length = 64)
    private String extTxId;

    @Column(nullable = false)
    private Money amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private AttemptStatus status;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Column(name = "next_check_at")
    private Instant nextCheckAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentAttempt() {
    }

    private PaymentAttempt(long legId, String provider, String merchantRequestId, Money amount, Instant now) {
        this.legId = legId;
        this.operation = AUTHORIZE;
        this.attemptNo = 1;
        this.provider = provider;
        this.merchantRequestId = merchantRequestId;
        this.amount = amount;
        this.status = AttemptStatus.SENDING;
        this.leaseUntil = now.plus(SENDING_LEASE);
        this.nextCheckAt = null;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static PaymentAttempt authorizeSending(long legId, String provider, String merchantRequestId,
            Money amount, Instant now) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("Attempt 금액은 0보다 커야 합니다");
        }
        return new PaymentAttempt(legId, provider, merchantRequestId, amount, now);
    }

    public void markSucceeded(String extTxId, Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        if (extTxId == null || extTxId.isBlank() || extTxId.length() > MAX_EXT_TX_ID_LENGTH) {
            throw new IllegalArgumentException("extTxId는 공백 아닌 " + MAX_EXT_TX_ID_LENGTH + "자 이하여야 합니다");
        }
        requireFrom(AttemptStatus.SUCCEEDED, AttemptStatus.SENDING, AttemptStatus.UNKNOWN);
        this.status = AttemptStatus.SUCCEEDED;
        this.extTxId = extTxId;
        this.updatedAt = now;
        clearSchedule();
    }

    public void markRejected(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        requireFrom(AttemptStatus.REJECTED, AttemptStatus.SENDING, AttemptStatus.UNKNOWN);
        this.status = AttemptStatus.REJECTED;
        this.updatedAt = now;
        clearSchedule();
    }

    /** SENDING에서만 UNKNOWN이 될 수 있다. lease는 비우고 다음 조회 시각을 둔다. */
    public void markUnknown(Instant now, Instant nextCheckAt) {
        Objects.requireNonNull(now, "now가 필요합니다");
        Objects.requireNonNull(nextCheckAt, "UNKNOWN에는 다음 조회 시각이 필요합니다");
        requireFrom(AttemptStatus.UNKNOWN, AttemptStatus.SENDING);
        this.status = AttemptStatus.UNKNOWN;
        this.leaseUntil = null;
        this.nextCheckAt = nextCheckAt;
        this.updatedAt = now;
    }

    private void clearSchedule() {
        this.leaseUntil = null;
        this.nextCheckAt = null;
    }

    private void requireFrom(AttemptStatus to, AttemptStatus... allowedFrom) {
        for (AttemptStatus allowed : allowedFrom) {
            if (status == allowed) {
                return;
            }
        }
        throw new IllegalStateException("Attempt 상태 전이 불가: " + status + " -> " + to);
    }

    /** 원장 참조. 성공한 외부 거래만 제공하며 같은 외부 거래는 항상 같은 문자열이다. */
    public String sourceRef() {
        if (status != AttemptStatus.SUCCEEDED) {
            throw new IllegalStateException("SUCCEEDED가 아닌 Attempt에는 sourceRef가 없습니다: " + status);
        }
        return provider + ":" + extTxId;
    }

    public Long id() {
        return id;
    }

    public long legId() {
        return legId;
    }

    public String operation() {
        return operation;
    }

    public int attemptNo() {
        return attemptNo;
    }

    public String provider() {
        return provider;
    }

    public String merchantRequestId() {
        return merchantRequestId;
    }

    public String extTxId() {
        return extTxId;
    }

    public Money amount() {
        return amount;
    }

    public AttemptStatus status() {
        return status;
    }

    public Instant leaseUntil() {
        return leaseUntil;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public Instant nextCheckAt() {
        return nextCheckAt;
    }
}
