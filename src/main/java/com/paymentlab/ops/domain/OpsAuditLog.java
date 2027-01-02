package com.paymentlab.ops.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 운영자가 상태를 바꾼 기록. 추가만 가능하고 수정·삭제 API는 없다. */
@Entity
@Table(name = "ops_audit_log")
public class OpsAuditLog {

    public static final String RETRY_RECOVERY_TASK = "RETRY_RECOVERY_TASK";
    public static final String RECOVERY_TASK = "RECOVERY_TASK";
    public static final String EARN_POINTS = "EARN_POINTS";
    public static final String POINT_LOT = "POINT_LOT";
    public static final String REGISTER_FEE_POLICY = "REGISTER_FEE_POLICY";
    public static final String FEE_POLICY_VERSION = "FEE_POLICY_VERSION";
    public static final String CLOSE_ISSUE = "CLOSE_ISSUE";
    public static final String RECONCILIATION_ISSUE = "RECONCILIATION_ISSUE";
    public static final String ABORT_SETTLEMENT_CLOSE = "ABORT_SETTLEMENT_CLOSE";
    public static final String SETTLEMENT_RUN = "SETTLEMENT_RUN";
    public static final String RECORD_ADJUSTMENT = "RECORD_ADJUSTMENT";
    public static final String SETTLEMENT_ADJUSTMENT = "SETTLEMENT_ADJUSTMENT";
    public static final String REVALIDATE_SOURCE_FILE = "REVALIDATE_SOURCE_FILE";
    public static final String IMPORT_FILE = "IMPORT_FILE";
    public static final String RETRY_OUTBOX_EVENT = "RETRY_OUTBOX_EVENT";
    public static final String OUTBOX_EVENT = "OUTBOX_EVENT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "operator_id", nullable = false, length = 64, updatable = false)
    private String operatorId;

    @Column(nullable = false, length = 32, updatable = false)
    private String action;

    @Column(name = "target_type", nullable = false, length = 32, updatable = false)
    private String targetType;

    @Column(name = "target_id", nullable = false, updatable = false)
    private long targetId;

    @Column(name = "before_state", nullable = false, length = 16, updatable = false)
    private String beforeState;

    @Column(name = "after_state", nullable = false, length = 16, updatable = false)
    private String afterState;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected OpsAuditLog() {
    }

    public OpsAuditLog(String operatorId, String action, String targetType, long targetId, String beforeState,
            String afterState, Instant createdAt) {
        this.operatorId = operatorId;
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.beforeState = beforeState;
        this.afterState = afterState;
        this.createdAt = createdAt;
    }

    public Long id() {
        return id;
    }
}
