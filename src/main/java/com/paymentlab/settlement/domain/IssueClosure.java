package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** 이슈 수동 종결 기록(4c 설계 5.6). 삽입만 하며, 이슈가 다시 열려도 남는다. */
@Entity
@Table(name = "issue_closure")
public class IssueClosure {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "issue_id", nullable = false, updatable = false)
    private long issueId;

    /** 종결한 때의 이슈 금액. */
    @Column(name = "expected_amount", updatable = false)
    private Long expectedAmount;

    @Column(name = "actual_amount", updatable = false)
    private Long actualAmount;

    @Column(nullable = false, length = 200, updatable = false)
    private String reason;

    @Column(name = "adjustment_id", updatable = false)
    private Long adjustmentId;

    @Column(name = "closed_by", nullable = false, length = 64, updatable = false)
    private String closedBy;

    @Column(name = "closed_at", nullable = false, updatable = false)
    private Instant closedAt;

    protected IssueClosure() {
    }

    private IssueClosure(long issueId, Long expectedAmount, Long actualAmount, String reason, Long adjustmentId,
            String closedBy, Instant closedAt) {
        this.issueId = issueId;
        this.expectedAmount = expectedAmount;
        this.actualAmount = actualAmount;
        this.reason = reason;
        this.adjustmentId = adjustmentId;
        this.closedBy = closedBy;
        this.closedAt = closedAt;
    }

    public static IssueClosure of(long issueId, Long expectedAmount, Long actualAmount, String reason,
            Long adjustmentId, String closedBy, Instant now) {
        return new IssueClosure(issueId, expectedAmount, actualAmount, reason, adjustmentId, closedBy,
                now.truncatedTo(ChronoUnit.MICROS));
    }

    public Long id() {
        return id;
    }

    public long issueId() {
        return issueId;
    }

    public Long expectedAmount() {
        return expectedAmount;
    }

    public Long actualAmount() {
        return actualAmount;
    }

    public String reason() {
        return reason;
    }

    public Long adjustmentId() {
        return adjustmentId;
    }

    public String closedBy() {
        return closedBy;
    }

    public Instant closedAt() {
        return closedAt;
    }
}
