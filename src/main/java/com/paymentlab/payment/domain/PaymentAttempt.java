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
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제사로 보내는 승인 시도 한 건. SENDING 동안만 lease를 가진다. */
@Entity
@Table(name = "payment_attempt")
public class PaymentAttempt {

    static final String AUTHORIZE = "AUTHORIZE";
    static final String CANCEL = "CANCEL";

    private static final int MAX_EXT_TX_ID_LENGTH = 64;
    private static final int MAX_POLICY_VERSION_LENGTH = 32;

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

    /** 컬럼 기본값 LEGACY는 V3 이전 행용이다. 엔티티는 항상 값을 명시해 저장한다. */
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "gateway_contract", nullable = false, length = 16)
    private GatewayContract gatewayContract;

    @Column(name = "route_policy_version", length = 32)
    private String routePolicyVersion;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "not_sent_reason", length = 32)
    private NotSentReason notSentReason;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentAttempt() {
    }

    private PaymentAttempt(long legId, String operation, int attemptNo, String provider, String merchantRequestId,
            Money amount, Instant now) {
        this.legId = legId;
        this.operation = operation;
        this.attemptNo = attemptNo;
        this.provider = provider;
        this.merchantRequestId = merchantRequestId;
        this.amount = amount;
        this.status = AttemptStatus.SENDING;
        this.nextCheckAt = null;
        this.gatewayContract = GatewayContract.WINDOWED;
        // 요청 시각 정밀도: DB DATETIME(6)과 같은 마이크로초로 맞춘다
        Instant truncated = now.truncatedTo(ChronoUnit.MICROS);
        this.createdAt = truncated;
        this.updatedAt = truncated;
        // lease도 절삭된 시각 기준이어야 메모리 값과 DB 재조회 값이 같다
        this.leaseUntil = truncated.plus(SENDING_LEASE);
    }

    public static PaymentAttempt authorizeSending(long legId, int attemptNo, String provider,
            String merchantRequestId, Money amount, String routePolicyVersion, Instant now) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("Attempt 금액은 0보다 커야 합니다");
        }
        if (attemptNo < 1) {
            throw new IllegalArgumentException("Attempt 번호는 1 이상이어야 합니다");
        }
        if (routePolicyVersion == null || routePolicyVersion.isBlank()
                || routePolicyVersion.length() > MAX_POLICY_VERSION_LENGTH) {
            throw new IllegalArgumentException(
                    "라우팅 정책 버전은 공백 아닌 " + MAX_POLICY_VERSION_LENGTH + "자 이하여야 합니다");
        }
        PaymentAttempt attempt = new PaymentAttempt(legId, AUTHORIZE, attemptNo, provider, merchantRequestId,
                amount, now);
        attempt.routePolicyVersion = routePolicyVersion;
        return attempt;
    }

    /** 취소 요청 시도. 승인과 같은 WINDOWED 계약·SENDING lease로 시작한다. */
    public static PaymentAttempt cancelSending(long legId, int attemptNo, String provider,
            String merchantRequestId, Money amount, Instant now) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("Attempt 금액은 0보다 커야 합니다");
        }
        if (attemptNo < 1) {
            throw new IllegalArgumentException("Attempt 번호는 1 이상이어야 합니다");
        }
        return new PaymentAttempt(legId, CANCEL, attemptNo, provider, merchantRequestId, amount, now);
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

    /**
     * 결제사에서 처리되지 않았음이 확정된 경우. WINDOWED 시도의 SENDING/UNKNOWN에서만 가능하다.
     * LEGACY는 유효 기한을 보장하지 못하므로 상태·일정을 바꾸기 전에 거부한다.
     */
    public void markNotSent(NotSentReason reason, Instant now) {
        Objects.requireNonNull(reason, "미전송 사유가 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        if (gatewayContract != GatewayContract.WINDOWED) {
            throw new IllegalStateException("WINDOWED가 아닌 Attempt는 NOT_SENT로 확정할 수 없습니다: " + gatewayContract);
        }
        if (reason == NotSentReason.CONFIRMED_NOT_PROCESSED) {
            requireFrom(AttemptStatus.NOT_SENT, AttemptStatus.SENDING, AttemptStatus.UNKNOWN);
        } else {
            // 연결 실패·서킷·벌크헤드는 요청이 나가기 전의 승인 시도에서만 확정할 수 있다
            if (!AUTHORIZE.equals(operation)) {
                throw new IllegalStateException("승인 Attempt만 라우팅 사유로 NOT_SENT가 될 수 있습니다: " + operation);
            }
            requireFrom(AttemptStatus.NOT_SENT, AttemptStatus.SENDING);
        }
        this.status = AttemptStatus.NOT_SENT;
        this.notSentReason = reason;
        this.updatedAt = now;
        clearSchedule();
    }

    /** UNKNOWN 상태에서 다음 조회 시각만 다시 잡는다. */
    public void rescheduleCheck(Instant now, Instant nextCheckAt) {
        Objects.requireNonNull(now, "now가 필요합니다");
        Objects.requireNonNull(nextCheckAt, "UNKNOWN에는 다음 조회 시각이 필요합니다");
        requireFrom(AttemptStatus.UNKNOWN, AttemptStatus.UNKNOWN);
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

    /**
     * 원장 참조. 성공한 외부 거래만 제공하며 같은 외부 거래는 항상 같은 문자열이다.
     * 취소는 "CANCEL:" 접두사를 붙여 승인과 구분한다. 결제사 이름에는 콜론과 예약어 CANCEL을 금지하므로
     * 두 형식이 같은 문자열이 될 수 없다.
     */
    public String sourceRef() {
        if (status != AttemptStatus.SUCCEEDED) {
            throw new IllegalStateException("SUCCEEDED가 아닌 Attempt에는 sourceRef가 없습니다: " + status);
        }
        if (CANCEL.equals(operation)) {
            return CANCEL + ":" + provider + ":" + extTxId;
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

    public String routePolicyVersion() {
        return routePolicyVersion;
    }

    public NotSentReason notSentReason() {
        return notSentReason;
    }

    public GatewayContract gatewayContract() {
        return gatewayContract;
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
