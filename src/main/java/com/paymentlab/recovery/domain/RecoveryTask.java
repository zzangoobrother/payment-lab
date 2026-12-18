package com.paymentlab.recovery.domain;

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
import java.util.Objects;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 미확정 Attempt를 결제사에 조회해 확정하는 복구 작업. Attempt당 작업 유형별로 하나만 둔다. */
@Entity
@Table(name = "recovery_task")
public class RecoveryTask {

    public static final String INQUIRE_AUTHORIZATION = "INQUIRE_AUTHORIZATION";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "attempt_id", nullable = false)
    private long attemptId;

    @Column(name = "task_type", nullable = false, length = 32)
    private String taskType;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private RecoveryTaskState state;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "next_run_at", nullable = false)
    private Instant nextRunAt;

    @Column(name = "lease_owner", length = 64)
    private String leaseOwner;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "last_outcome", length = 32)
    private RecoveryOutcome lastOutcome;

    @Column(name = "alerted_at")
    private Instant alertedAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected RecoveryTask() {
    }

    private RecoveryTask(long attemptId, Instant nextRunAt, Instant now) {
        this.attemptId = attemptId;
        this.taskType = INQUIRE_AUTHORIZATION;
        this.state = RecoveryTaskState.PENDING;
        this.retryCount = 0;
        this.nextRunAt = nextRunAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static RecoveryTask inquireAuthorization(long attemptId, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        return new RecoveryTask(attemptId, nextRunAt, now);
    }

    /** 작업자가 lease를 잡는다. 이미 끝난 작업은 잡을 수 없다. */
    public void claim(String owner, Instant leaseUntil, Instant now) {
        requirePending("claim");
        Objects.requireNonNull(owner, "owner가 필요합니다");
        Objects.requireNonNull(leaseUntil, "leaseUntil이 필요합니다");
        this.leaseOwner = owner;
        this.leaseUntil = leaseUntil;
        this.updatedAt = now;
    }

    public void complete(Instant now) {
        requirePending("complete");
        this.state = RecoveryTaskState.DONE;
        clearLease();
        this.updatedAt = now;
    }

    /** 조회 결과가 미확정이라 다시 시도한다. 재시도 횟수를 늘리고 lease를 비운다. */
    public void reschedule(RecoveryOutcome outcome, Instant nextRunAt, Instant now) {
        requirePending("reschedule");
        Objects.requireNonNull(outcome, "outcome이 필요합니다");
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        this.retryCount++;
        this.lastOutcome = outcome;
        this.nextRunAt = nextRunAt;
        clearLease();
        this.updatedAt = now;
    }

    /**
     * 요청 경로(TX2 Unknown)가 첫 조회 시각을 앞당긴다. 재시도 횟수와 lease는 건드리지 않고,
     * 이미 더 이른 시각이면 그대로 둔다.
     */
    public void pullForward(Instant nextRunAt, Instant now) {
        requirePending("pullForward");
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        if (nextRunAt.isBefore(this.nextRunAt)) {
            this.nextRunAt = nextRunAt;
        }
        this.updatedAt = now;
    }

    public void markAlerted(Instant now) {
        this.alertedAt = now;
        this.updatedAt = now;
    }

    private void clearLease() {
        this.leaseOwner = null;
        this.leaseUntil = null;
    }

    private void requirePending(String action) {
        if (state != RecoveryTaskState.PENDING) {
            throw new IllegalStateException("PENDING이 아닌 작업은 " + action + "할 수 없습니다: " + state);
        }
    }

    public Long id() {
        return id;
    }

    public long attemptId() {
        return attemptId;
    }

    public String taskType() {
        return taskType;
    }

    public RecoveryTaskState state() {
        return state;
    }

    public int retryCount() {
        return retryCount;
    }

    public Instant nextRunAt() {
        return nextRunAt;
    }

    public String leaseOwner() {
        return leaseOwner;
    }

    public Instant leaseUntil() {
        return leaseUntil;
    }

    public RecoveryOutcome lastOutcome() {
        return lastOutcome;
    }

    public Instant alertedAt() {
        return alertedAt;
    }

    public long version() {
        return version;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
