package com.paymentlab.settlement.domain;

import com.paymentlab.settlement.application.PayoutGroupKey;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 회차가 준비 때 고정한 대상 하나(지급 그룹 또는 조정)와 포함·제외 판정. 만든 뒤 바뀌는 것은 processed뿐이다.
 */
@Entity
@Table(name = "settlement_run_target")
public class SettlementRunTarget {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false, updatable = false)
    private long runId;

    @Column(name = "source_ref", nullable = false, length = 400, updatable = false)
    private String sourceRef;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16, updatable = false)
    private TargetKind kind;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16, updatable = false)
    private TargetDisposition disposition;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "exclusion_reason", length = 32, updatable = false)
    private ExclusionReason exclusionReason;

    /** 그룹 대상에만 있다. */
    @Column(length = 16, updatable = false)
    private String provider;

    @Column(name = "payout_group_id", length = 64, updatable = false)
    private String payoutGroupId;

    /** 조정 대상에만 있다. */
    @Column(name = "adjustment_id", updatable = false)
    private Long adjustmentId;

    @Column(name = "open_issue_count", nullable = false, updatable = false)
    private int openIssueCount;

    @Column(name = "closed_issue_count", nullable = false, updatable = false)
    private int closedIssueCount;

    @Column(nullable = false)
    private boolean processed;

    protected SettlementRunTarget() {
    }

    private SettlementRunTarget(long runId, String sourceRef, TargetKind kind, TargetDisposition disposition,
            ExclusionReason exclusionReason) {
        this.runId = runId;
        this.sourceRef = sourceRef;
        this.kind = kind;
        this.disposition = disposition;
        this.exclusionReason = exclusionReason;
    }

    public static SettlementRunTarget group(long runId, PayoutGroupKey key, TargetDisposition disposition,
            ExclusionReason reason, int openIssueCount, int closedIssueCount) {
        SettlementRunTarget target = new SettlementRunTarget(runId,
                SourceRef.of("PAYOUT", key.provider(), key.payoutGroupId()), TargetKind.GROUP, disposition, reason);
        target.provider = key.provider();
        target.payoutGroupId = key.payoutGroupId();
        target.openIssueCount = openIssueCount;
        target.closedIssueCount = closedIssueCount;
        return target;
    }

    public static SettlementRunTarget adjustment(long runId, SettlementAdjustment adjustment) {
        SettlementRunTarget target = new SettlementRunTarget(runId,
                SourceRef.of("ADJ", adjustment.adjustmentRef()), TargetKind.ADJUSTMENT, TargetDisposition.INCLUDED,
                null);
        target.adjustmentId = adjustment.id();
        return target;
    }

    public void markProcessed() {
        if (disposition != TargetDisposition.INCLUDED) {
            throw new IllegalStateException("제외한 대상은 처리하지 않습니다: " + sourceRef);
        }
        this.processed = true;
    }

    public Long id() {
        return id;
    }

    public long runId() {
        return runId;
    }

    public String sourceRef() {
        return sourceRef;
    }

    public TargetKind kind() {
        return kind;
    }

    public TargetDisposition disposition() {
        return disposition;
    }

    public ExclusionReason exclusionReason() {
        return exclusionReason;
    }

    public String provider() {
        return provider;
    }

    public String payoutGroupId() {
        return payoutGroupId;
    }

    public Long adjustmentId() {
        return adjustmentId;
    }

    public int openIssueCount() {
        return openIssueCount;
    }

    public int closedIssueCount() {
        return closedIssueCount;
    }

    public boolean processed() {
        return processed;
    }
}
