package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** 확정한 항목에 대한 조정(4c 설계 5.8). 삽입만 한다. */
@Entity
@Table(name = "settlement_adjustment")
public class SettlementAdjustment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "adjustment_ref", nullable = false, length = 64, updatable = false)
    private String adjustmentRef;

    @Column(name = "target_item_id", nullable = false, updatable = false)
    private long targetItemId;

    @Column(name = "target_line_id", updatable = false)
    private Long targetLineId;

    /** 부호 있는 원 단위이며 0이 아니다. */
    @Column(nullable = false, updatable = false)
    private long amount;

    @Column(nullable = false, length = 200, updatable = false)
    private String reason;

    @Column(name = "created_by", nullable = false, length = 64, updatable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected SettlementAdjustment() {
    }

    private SettlementAdjustment(String adjustmentRef, long targetItemId, Long targetLineId, long amount,
            String reason, String createdBy, Instant createdAt) {
        this.adjustmentRef = adjustmentRef;
        this.targetItemId = targetItemId;
        this.targetLineId = targetLineId;
        this.amount = amount;
        this.reason = reason;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
    }

    public static SettlementAdjustment record(String adjustmentRef, long targetItemId, Long targetLineId,
            long amount, String reason, String createdBy, Instant now) {
        return new SettlementAdjustment(adjustmentRef, targetItemId, targetLineId, amount, reason, createdBy,
                now.truncatedTo(ChronoUnit.MICROS));
    }

    public Long id() {
        return id;
    }

    public String adjustmentRef() {
        return adjustmentRef;
    }

    public long targetItemId() {
        return targetItemId;
    }

    public Long targetLineId() {
        return targetLineId;
    }

    public long amount() {
        return amount;
    }

    public String reason() {
        return reason;
    }

    public String createdBy() {
        return createdBy;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
