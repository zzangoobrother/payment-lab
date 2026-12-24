package com.paymentlab.settlement.domain;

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
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 카드 원장 한 줄에 대한 매입 청구(설계 5.6). updatedAt은 만들 때와 상태를 바꿀 때 기록한다. */
@Entity
@Table(name = "acquisition_request")
public class AcquisitionRequest {

    private static final String REQUEST_ID_PREFIX = "ACQ-";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "request_id", nullable = false, length = 64)
    private String requestId;

    @Column(name = "payment_entry_id", nullable = false)
    private long paymentEntryId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private AcquisitionKind kind;

    @Column(nullable = false, length = 16)
    private String provider;

    @Column(name = "merchant_id", nullable = false, length = 32)
    private String merchantId;

    @Column(nullable = false)
    private Money amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private AcquisitionRequestStatus status;

    @Column(name = "reject_code", length = 64)
    private String rejectCode;

    @Column(name = "business_date", nullable = false)
    private LocalDate businessDate;

    @Column(name = "submit_count", nullable = false)
    private int submitCount;

    @Column(name = "submitted_at")
    private Instant submittedAt;

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected AcquisitionRequest() {
    }

    private AcquisitionRequest(CardEntry entry, AcquisitionKind kind, AcquisitionRequestStatus initial,
            String merchantId, LocalDate businessDate, Instant now) {
        this.requestId = REQUEST_ID_PREFIX + entry.entryId();
        this.paymentEntryId = entry.entryId();
        this.kind = kind;
        this.provider = entry.provider();
        this.merchantId = merchantId;
        this.amount = entry.amount();
        this.status = initial;
        this.businessDate = businessDate;
        this.createdAt = truncate(now);
        this.updatedAt = this.createdAt;
    }

    /** @param initial CREATED 또는 NETTED */
    public static AcquisitionRequest create(CardEntry entry, AcquisitionKind kind, AcquisitionRequestStatus initial,
            String merchantId, LocalDate businessDate, Instant now) {
        if (initial != AcquisitionRequestStatus.CREATED && initial != AcquisitionRequestStatus.NETTED) {
            throw new IllegalArgumentException("청구는 CREATED 또는 NETTED로만 만듭니다: " + initial);
        }
        return new AcquisitionRequest(entry, kind, initial, merchantId, businessDate, now);
    }

    /** 한 번도 보내지 않은 청구면 true. */
    public boolean isUnsent() {
        return status == AcquisitionRequestStatus.CREATED && submitCount == 0;
    }

    /** 결제사가 접수했거나 접수했을 수 있으면 true. */
    public boolean isSent() {
        return status == AcquisitionRequestStatus.ACCEPTED || status == AcquisitionRequestStatus.UNKNOWN
                || (status == AcquisitionRequestStatus.CREATED && submitCount > 0);
    }

    /** 매입 전 취소. 보낸 적 있는 청구는 결제사가 접수했을 수 있어 바꿀 수 없다. */
    public void net(Instant now) {
        if (!isUnsent()) {
            throw new IllegalStateException("보낸 적 없는 CREATED 청구만 NETTED로 바꿉니다: requestId=" + requestId
                    + ", status=" + status + ", submitCount=" + submitCount);
        }
        status = AcquisitionRequestStatus.NETTED;
        updatedAt = truncate(now);
    }

    /** 전송 직전에 부른다. */
    public void markSubmitting(Instant now) {
        submitCount++;
        submittedAt = truncate(now);
        updatedAt = submittedAt;
    }

    /**
     * 현재 CREATED, UNKNOWN일 때만 반영하고 true. 최종 상태는 덮어쓰지 않는다.
     *
     * @param result 전송 결과인 ACCEPTED, REJECTED, UNKNOWN. 그 밖의 값은 거부한다
     */
    public boolean applyResult(AcquisitionRequestStatus result, String rejectCode, Instant now) {
        if (result != AcquisitionRequestStatus.ACCEPTED && result != AcquisitionRequestStatus.REJECTED
                && result != AcquisitionRequestStatus.UNKNOWN) {
            throw new IllegalArgumentException("전송 결과가 아닌 상태입니다: " + result);
        }
        if (status != AcquisitionRequestStatus.CREATED && status != AcquisitionRequestStatus.UNKNOWN) {
            return false;
        }
        this.status = result;
        this.rejectCode = rejectCode;
        this.updatedAt = truncate(now);
        return true;
    }

    private static Instant truncate(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS);
    }

    public Long id() {
        return id;
    }

    public String requestId() {
        return requestId;
    }

    public long paymentEntryId() {
        return paymentEntryId;
    }

    public AcquisitionKind kind() {
        return kind;
    }

    public String provider() {
        return provider;
    }

    public String merchantId() {
        return merchantId;
    }

    public Money amount() {
        return amount;
    }

    public AcquisitionRequestStatus status() {
        return status;
    }

    public String rejectCode() {
        return rejectCode;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public int submitCount() {
        return submitCount;
    }

    public Instant submittedAt() {
        return submittedAt;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
