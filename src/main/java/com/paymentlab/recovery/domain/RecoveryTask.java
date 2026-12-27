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

/**
 * Attempt 하나를 끝까지 처리하는 복구 작업. 미확정 결과를 결제사에 조회하거나 보상 취소를 전송한다.
 * Attempt당 작업 유형별로 하나만 둔다.
 */
@Entity
@Table(name = "recovery_task")
public class RecoveryTask {

    public static final String INQUIRE_AUTHORIZATION = "INQUIRE_AUTHORIZATION";
    public static final String INQUIRE_CANCELLATION = "INQUIRE_CANCELLATION";
    public static final String SEND_COMPENSATION_CANCEL = "SEND_COMPENSATION_CANCEL";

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

    /** 조회 결과를 반영하다 실패한 연속 횟수. 반영에 성공하거나 재조회로 넘어가면 0으로 돌린다. */
    @Column(name = "apply_failure_count", nullable = false)
    private int applyFailureCount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "last_failure", length = 32)
    private ApplyFailure lastFailure;

    @Column(name = "parked_at")
    private Instant parkedAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected RecoveryTask() {
    }

    private RecoveryTask(long attemptId, String taskType, Instant nextRunAt, Instant now) {
        this.attemptId = attemptId;
        this.taskType = taskType;
        this.state = RecoveryTaskState.PENDING;
        this.retryCount = 0;
        this.nextRunAt = nextRunAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static RecoveryTask inquireAuthorization(long attemptId, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        return new RecoveryTask(attemptId, INQUIRE_AUTHORIZATION, nextRunAt, now);
    }

    public static RecoveryTask inquireCancellation(long attemptId, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        return new RecoveryTask(attemptId, INQUIRE_CANCELLATION, nextRunAt, now);
    }

    /** 보상 취소 Attempt를 결제사에 전송할 작업. */
    public static RecoveryTask sendCompensationCancel(long attemptId, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        return new RecoveryTask(attemptId, SEND_COMPENSATION_CANCEL, nextRunAt, now);
    }

    /**
     * 작업자가 lease를 잡는다. 모든 조건을 확인한 뒤에만 필드를 바꾼다.
     * 조건: PENDING, nextRunAt <= now, 기존 lease가 없거나 leaseUntil < now(SQL의 lease_until < :now와 같은 경계),
     * 새 leaseUntil > now, owner는 공백 아닌 64자 이하.
     */
    public void claim(String owner, Instant leaseUntil, Instant now) {
        requireClaimArguments(owner, leaseUntil, now);
        requirePending("claim");
        if (nextRunAt.isAfter(now)) {
            throw new IllegalStateException("아직 실행 시각이 아닌 작업은 선점할 수 없습니다: nextRunAt=" + nextRunAt);
        }
        takeLease(owner, leaseUntil, now);
    }

    /**
     * 정찰용 선점. 대상은 응답 없음으로 기다리며 실행 시각이 아직 오지 않은 조회 작업뿐이다. 시각이 된 작업을 정찰로
     * 가져가면 실패해도 일정이 그대로라 바로 다시 조회한다. 그런 작업은 {@link #claim}이 맡는다.
     * 보상 취소 전송은 정찰하면 취소가 실제로 다시 나가므로 거부한다.
     */
    public void claimForProbe(String owner, Instant leaseUntil, Instant now) {
        requireClaimArguments(owner, leaseUntil, now);
        requirePending("claimForProbe");
        if (!INQUIRE_AUTHORIZATION.equals(taskType) && !INQUIRE_CANCELLATION.equals(taskType)) {
            throw new IllegalStateException("조회 작업만 정찰할 수 있습니다: " + taskType);
        }
        if (lastOutcome != RecoveryOutcome.NO_RESPONSE) {
            throw new IllegalStateException("응답 없음으로 기다리는 작업만 정찰할 수 있습니다: " + lastOutcome);
        }
        if (applyFailureCount != 0) {
            throw new IllegalStateException("반영에 실패한 작업은 정찰하지 않습니다: " + applyFailureCount);
        }
        if (!nextRunAt.isAfter(now)) {
            throw new IllegalStateException("이미 실행할 시각이 된 작업은 정찰하지 않습니다: nextRunAt=" + nextRunAt);
        }
        takeLease(owner, leaseUntil, now);
    }

    /** 정찰이 응답을 받지 못했다. lease를 비우고 실패를 본 시각만 남긴다. 횟수·다음 시각·직전 결과는 그대로다. */
    public void releaseProbe(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("releaseProbe");
        clearLease();
        this.updatedAt = now;
    }

    /**
     * 결제사가 다시 답했으므로 응답 없음으로 기다리던 조회를 지금으로 당긴다(설계 5.4). 횟수와 직전 결과는 그대로다.
     * aliveAt은 결제사가 살아 있음을 마지막으로 확인한 시각이고, 그보다 먼저 실패한 작업만 당긴다.
     */
    public void bringForward(Instant aliveAt, Instant now) {
        Objects.requireNonNull(aliveAt, "aliveAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("bringForward");
        if (!INQUIRE_AUTHORIZATION.equals(taskType) && !INQUIRE_CANCELLATION.equals(taskType)) {
            throw new IllegalStateException("조회 작업만 당길 수 있습니다: " + taskType);
        }
        if (lastOutcome != RecoveryOutcome.NO_RESPONSE) {
            throw new IllegalStateException("응답 없음으로 기다리는 작업만 당길 수 있습니다: " + lastOutcome);
        }
        if (leaseUntil != null && !leaseUntil.isBefore(now)) {
            throw new IllegalStateException("유효한 lease가 있는 작업은 당길 수 없습니다: leaseUntil=" + leaseUntil);
        }
        if (applyFailureCount != 0) {
            throw new IllegalStateException("반영에 실패한 작업은 당기지 않습니다: " + applyFailureCount);
        }
        if (!nextRunAt.isAfter(now)) {
            throw new IllegalStateException("이미 실행할 시각이 된 작업입니다: nextRunAt=" + nextRunAt);
        }
        if (!updatedAt.isBefore(aliveAt)) {
            throw new IllegalStateException("살아남을 확인한 뒤에 실패한 작업은 당기지 않습니다: updatedAt=" + updatedAt);
        }
        this.nextRunAt = now;
        this.updatedAt = now;
    }

    private static void requireClaimArguments(String owner, Instant leaseUntil, Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        Objects.requireNonNull(leaseUntil, "leaseUntil이 필요합니다");
        if (owner == null || owner.isBlank() || owner.length() > MAX_LEASE_OWNER_LENGTH) {
            throw new IllegalArgumentException("owner는 공백 아닌 " + MAX_LEASE_OWNER_LENGTH + "자 이하여야 합니다");
        }
    }

    private void takeLease(String owner, Instant leaseUntil, Instant now) {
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
        this.applyFailureCount = 0;
        clearLease();
        this.updatedAt = now;
    }

    /**
     * 반영은 끝났지만 자동으로 더 진행할 수 없어 격리한다(보상 취소 거절·시도 상한). 반영에 성공한 것이므로
     * 반영 실패 횟수는 0으로 돌린다.
     */
    public void park(RecoveryOutcome outcome, Instant now) {
        Objects.requireNonNull(outcome, "outcome이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("park");
        this.state = RecoveryTaskState.PARKED;
        this.lastOutcome = outcome;
        this.parkedAt = now;
        this.applyFailureCount = 0;
        clearLease();
        this.updatedAt = now;
    }

    /** 이번 결과를 반영할 때 이어서 셀 재시도 횟수. 응답 없음 뒤에 처음으로 NOT_FOUND·PENDING이 오면 0이다. */
    public int retriesBefore(RecoveryOutcome outcome) {
        boolean answeredAfterOutage = lastOutcome == RecoveryOutcome.NO_RESPONSE
                && (outcome == RecoveryOutcome.NOT_FOUND || outcome == RecoveryOutcome.PENDING);
        return answeredAfterOutage ? 0 : retryCount;
    }

    /** 조회 결과가 미확정이라 다시 시도한다. 재시도 횟수를 retriesBefore(outcome)에서 하나 늘리고 lease를 비운다. */
    public void reschedule(RecoveryOutcome outcome, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(outcome, "outcome이 필요합니다");
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("reschedule");
        this.retryCount = retriesBefore(outcome) + 1;
        this.applyFailureCount = 0;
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

    /**
     * 조회 결과를 반영하지 못한 실패를 기록한다. 횟수를 늘리고 lease를 비우며 retryCount는 유지한다.
     * 횟수가 maxFailures에 닿으면 PARKED로 격리하고 true, 아니면 nextRunAt으로 재예약하고 false를 돌려준다.
     */
    public boolean recordApplyFailure(ApplyFailure failure, int maxFailures, Instant nextRunAt, Instant now) {
        Objects.requireNonNull(failure, "failure가 필요합니다");
        Objects.requireNonNull(nextRunAt, "nextRunAt이 필요합니다");
        Objects.requireNonNull(now, "now가 필요합니다");
        requirePending("recordApplyFailure");
        this.applyFailureCount++;
        this.lastFailure = failure;
        clearLease();
        this.updatedAt = now;
        if (applyFailureCount >= maxFailures) {
            this.state = RecoveryTaskState.PARKED;
            this.parkedAt = now;
            return true;
        }
        this.nextRunAt = nextRunAt;
        return false;
    }

    /**
     * 격리 이후 늦게 도착한 TX2가 유효한 확정 결과를 반영할 때 작업을 완료한다.
     * 격리 이력(parked_at, last_failure)은 유지한다.
     * 운영자 재시도는 retryNow를 사용한다.
     */
    public void completeFromParked(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        if (state != RecoveryTaskState.PARKED) {
            throw new IllegalStateException("PARKED가 아닌 작업은 completeFromParked할 수 없습니다: " + state);
        }
        this.state = RecoveryTaskState.DONE;
        this.applyFailureCount = 0;
        clearLease();
        this.updatedAt = now;
    }

    /** retryNow의 결과. before는 호출 직전 상태, changed는 실제로 바뀌었는지다. */
    public record RetryResult(RecoveryTaskState before, boolean changed) {
    }

    /**
     * 운영자가 지금 바로 다시 실행되게 한다. PARKED는 PENDING으로 풀고 횟수·격리 시각을 비운다.
     * PENDING은 lease가 없거나 만료됐을 때만 nextRunAt을 now로 당기고, 이미 now면 아무것도 바꾸지 않는다.
     * 유효한 lease가 있는 PENDING과 DONE은 거부한다.
     */
    public RetryResult retryNow(Instant now) {
        Objects.requireNonNull(now, "now가 필요합니다");
        RecoveryTaskState before = state;
        if (state == RecoveryTaskState.PARKED) {
            this.state = RecoveryTaskState.PENDING;
            this.applyFailureCount = 0;
            this.parkedAt = null;
            this.nextRunAt = now;
            this.updatedAt = now;
            return new RetryResult(before, true);
        }
        if (state != RecoveryTaskState.PENDING) {
            throw new IllegalStateException("PENDING·PARKED가 아닌 작업은 즉시 재시도할 수 없습니다: " + state);
        }
        if (leaseUntil != null && !leaseUntil.isBefore(now)) {
            throw new IllegalStateException("유효한 lease가 있는 작업은 즉시 재시도할 수 없습니다: leaseUntil=" + leaseUntil);
        }
        if (nextRunAt.equals(now)) {
            return new RetryResult(before, false);
        }
        this.nextRunAt = now;
        this.updatedAt = now;
        return new RetryResult(before, true);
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

    public int applyFailureCount() {
        return applyFailureCount;
    }

    public ApplyFailure lastFailure() {
        return lastFailure;
    }

    public Instant parkedAt() {
        return parkedAt;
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
