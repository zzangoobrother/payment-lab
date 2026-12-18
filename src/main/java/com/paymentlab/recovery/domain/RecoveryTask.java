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

    private static final int MAX_LEASE_OWNER_LENGTH = 64;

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

    /**
     * 작업자가 lease를 잡는다. 모든 조건을 확인한 뒤에만 필드를 바꾼다.
     * 조건: PENDING, nextRunAt <= now, 기존 lease가 없거나 leaseUntil < now(SQL의 lease_until < :now와 같은 경계),
     * 새 leaseUntil > now, owner는 공백 아닌 64자 이하.
     */
    public void claim(String owner, Instant leaseUntil, Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        Objects.requireNonNull(leaseUntil, "leaseUntil이 필요합니다");
        if (owner == null || owner.isBlank() || owner.length() > MAX_LEASE_OWNER_LENGTH) {
            throw new IllegalArgumentException("owner는 공백 아닌 " + MAX_LEASE_OWNER_LENGTH + "자 이하여야 합니다");
        }
        requirePending("claim");
        if (nextRunAt.isAfter(now)) {
            throw new IllegalStateException("아직 실행 시각이 아닌 작업은 선점할 수 없습니다: nextRunAt=" + nextRunAt);
        }
        if (this.leaseUntil != null && !this.leaseUntil.isBefore(now)) {
            throw new IllegalStateException("유효한 lease가 있는 작업은 선점할 수 없습니다: leaseUntil=" + this.leaseUntil);
        }
        if (!leaseUntil.isAfter(now)) {
            throw new IllegalArgumentException("새 leaseUntil은 now보다 미래여야 합니다");
        }
        this.leaseOwner = owner;
        this.leaseUntil = leaseUntil;
        this.updatedAt = now;
    }

    public void complete(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("complete");
        this.state = RecoveryTaskState.DONE;
        clearLease();
        this.updatedAt = now;
    }

    /** 조회 결과가 미확정이라 다시 시도한다. 재시도 횟수를 늘리고 lease를 비운다. */
    public void reschedule(RecoveryOutcome outcome, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(outcome, "outcome이 필요합니다");
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("reschedule");
        this.retryCount++;
        this.lastOutcome = outcome;
        this.nextRunAt = nextRunAt;
        clearLease();
        this.updatedAt = now;
    }

    /**
     * 요청 경로(TX2 Unknown)가 다음 실행 시각을 주어진 값으로 맞춘다. Attempt의 next_check_at과
     * 같은 값을 유지해야 하므로 더 이르거나 늦은 시각 모두 그대로 설정한다.
     * 재시도 횟수는 유지하고 lease는 해제한다. nextRunAt이 "그 시각부터 선점 가능"을 뜻해야 하기 때문이다.
     * 이미 선점한 작업자의 조회와 겹칠 수 있지만, 조회는 신규 승인을 만들지 않는다. Mock은 기한이 지난 무기록 요청에
     * NOT_PROCESSED를 저장하나 같은 requestId의 먼저 저장된 판정을 재사용하고 기본키가 중복 행을 막는다.
     * 이전 작업자의 늦은 반영은 선점 version·owner 검사로 차단한다(Task 7에서 구현).
     */
    public void scheduleAfterUnknown(Instant nextRunAt, Instant now) {
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("scheduleAfterUnknown");
        this.nextRunAt = nextRunAt;
        clearLease();
        this.updatedAt = now;
    }

    /** 최초 알림 시각만 기록한다. 최초 기록이면 true, 이미 있으면 아무것도 바꾸지 않고 false. */
    public boolean markAlerted(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("markAlerted");
        if (alertedAt != null) {
            return false;
        }
        this.alertedAt = now;
        this.updatedAt = now;
        return true;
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
