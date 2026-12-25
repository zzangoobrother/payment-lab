package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 영업일 마감의 회차(4c 설계 5.3). (businessDate, revision)으로 하나이고, PREPARED 회차는 전체에서 하나뿐이다
 * (prepared_marker 생성 컬럼의 유일 제약이며 매핑하지 않는다). version 컬럼이 없으므로 전이는 행을 잠가 읽은 뒤에 한다.
 */
@Entity
@Table(name = "settlement_run")
public class SettlementRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "business_date", nullable = false, updatable = false)
    private LocalDate businessDate;

    @Column(nullable = false, updatable = false)
    private int revision;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private SettlementRunStatus status;

    /** 준비 때 고정한 정책 버전. 적용할 버전이 없었으면 null. */
    @Column(name = "policy_version", length = 32, updatable = false)
    private String policyVersion;

    /** CLOSED일 때만 있다. */
    @Column(name = "snapshot_hash", length = 64)
    private String snapshotHash;

    @Column(name = "item_count", nullable = false)
    private int itemCount;

    @Column(name = "prepared_by", nullable = false, length = 64, updatable = false)
    private String preparedBy;

    @Column(name = "prepare_reason", nullable = false, length = 200, updatable = false)
    private String prepareReason;

    @Column(name = "prepared_at", nullable = false, updatable = false)
    private Instant preparedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "aborted_by", length = 64)
    private String abortedBy;

    @Column(name = "abort_reason", length = 200)
    private String abortReason;

    @Column(name = "aborted_at")
    private Instant abortedAt;

    protected SettlementRun() {
    }

    private SettlementRun(LocalDate businessDate, int revision, String policyVersion, String preparedBy,
            String prepareReason, Instant preparedAt) {
        this.businessDate = businessDate;
        this.revision = revision;
        this.status = SettlementRunStatus.PREPARED;
        this.policyVersion = policyVersion;
        this.preparedBy = preparedBy;
        this.prepareReason = prepareReason;
        this.preparedAt = preparedAt;
    }

    public static SettlementRun prepare(LocalDate businessDate, int revision, String policyVersion,
            String preparedBy, String reason, Instant now) {
        return new SettlementRun(businessDate, revision, policyVersion, preparedBy, reason, truncate(now));
    }

    public void close(String snapshotHash, int itemCount, Instant now) {
        requirePrepared();
        this.status = SettlementRunStatus.CLOSED;
        this.snapshotHash = snapshotHash;
        this.itemCount = itemCount;
        this.closedAt = truncate(now);
    }

    public void abort(String abortedBy, String reason, Instant now) {
        requirePrepared();
        this.status = SettlementRunStatus.ABORTED;
        this.abortedBy = abortedBy;
        this.abortReason = reason;
        this.abortedAt = truncate(now);
    }

    private void requirePrepared() {
        if (status != SettlementRunStatus.PREPARED) {
            throw new IllegalStateException("PREPARED 회차만 바꿀 수 있습니다: id=" + id + ", status=" + status);
        }
    }

    private static Instant truncate(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS);
    }

    public Long id() {
        return id;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public int revision() {
        return revision;
    }

    public SettlementRunStatus status() {
        return status;
    }

    public String policyVersion() {
        return policyVersion;
    }

    public String snapshotHash() {
        return snapshotHash;
    }

    public int itemCount() {
        return itemCount;
    }

    public String preparedBy() {
        return preparedBy;
    }

    public String prepareReason() {
        return prepareReason;
    }

    public Instant preparedAt() {
        return preparedAt;
    }

    public Instant closedAt() {
        return closedAt;
    }

    public String abortedBy() {
        return abortedBy;
    }

    public String abortReason() {
        return abortReason;
    }

    public Instant abortedAt() {
        return abortedAt;
    }
}
