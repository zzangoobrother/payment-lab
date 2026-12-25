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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 정산 작업 실행 하나의 기록. 배타와 실행 소유 확인의 기준이며 지우지 않는다.
 * version 컬럼이 없으므로 변경은 반드시 행을 잠가 읽은 뒤에 한다.
 */
@Entity
@Table(name = "settlement_job_run")
public class SettlementJobRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "job_type", nullable = false, length = 32)
    private JobType jobType;

    @Column(name = "business_date", nullable = false)
    private LocalDate businessDate;

    @Column(nullable = false, length = 64)
    private String scope;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private JobRunStatus status;

    @Column(name = "lease_until", nullable = false)
    private Instant leaseUntil;

    @Column(name = "triggered_by", nullable = false, length = 64)
    private String triggeredBy;

    @Column(nullable = false, length = 200)
    private String reason;

    /** 마지막으로 커밋된 처리 건수(JSON). */
    @Column(length = 1000)
    private String summary;

    /** 실패한 실행의 코드. FAILED가 아니면 null. */
    @Column(name = "failure_code", length = 64)
    private String failureCode;

    /** 실패한 파일들의 요약. 파일에 관한 실패 코드에만 있다. */
    @Column(name = "failure_detail", length = 255)
    private String failureDetail;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    protected SettlementJobRun() {
    }

    private SettlementJobRun(JobType jobType, LocalDate businessDate, String scope, String triggeredBy,
            String reason, Instant leaseUntil, Instant now) {
        this.jobType = jobType;
        this.businessDate = businessDate;
        this.scope = scope;
        this.status = JobRunStatus.RUNNING;
        this.leaseUntil = leaseUntil;
        this.triggeredBy = triggeredBy;
        this.reason = reason;
        this.startedAt = now;
    }

    public static SettlementJobRun start(JobType jobType, LocalDate businessDate, String scope, String triggeredBy,
            String reason, Instant leaseUntil, Instant now) {
        return new SettlementJobRun(jobType, businessDate, scope, triggeredBy, reason, leaseUntil, now);
    }

    /** 이 실행이 도는 동안 새 작업을 시작할 수 없으면 true. 대사와 마감은 모든 작업과 배타이며 영업일은 보지 않는다. */
    public boolean conflictsWith(JobType otherType, String otherScope) {
        return excludesAll(jobType) || excludesAll(otherType)
                || (jobType == otherType && scope.equals(otherScope));
    }

    private static boolean excludesAll(JobType type) {
        return type == JobType.RECONCILE || type == JobType.CLOSE_SETTLEMENT;
    }

    public boolean isRunning() {
        return status == JobRunStatus.RUNNING;
    }

    /** RUNNING인데 leaseUntil ≤ now면 중단된 실행이다. */
    public boolean isExpired(Instant now) {
        return isRunning() && !leaseUntil.isAfter(now);
    }

    public void extendLease(Instant leaseUntil) {
        requireRunning();
        this.leaseUntil = leaseUntil;
    }

    public void recordSummary(String summary) {
        requireRunning();
        this.summary = summary;
    }

    public void succeed(Instant now) {
        finish(JobRunStatus.SUCCEEDED, now);
    }

    /**
     * 요약은 마지막으로 커밋된 값을 그대로 둔다.
     *
     * @param failureCode 실패 코드 이름. 이 메서드로 실패시킨 실행에는 코드가 있다. V12 이전의 FAILED 행은 비어 있다
     * @param detail      실패 상세. 없으면 null
     */
    public void fail(Instant now, String failureCode, String detail) {
        if (failureCode == null || failureCode.isBlank()) {
            throw new IllegalArgumentException("실패 코드가 없습니다: id=" + id);
        }
        finish(JobRunStatus.FAILED, now);
        this.failureCode = failureCode;
        this.failureDetail = detail;
    }

    /** 요약은 마지막으로 커밋된 값을 그대로 둔다. */
    public void abandon(Instant now) {
        finish(JobRunStatus.ABANDONED, now);
    }

    private void finish(JobRunStatus result, Instant now) {
        requireRunning();
        this.status = result;
        this.finishedAt = now;
    }

    private void requireRunning() {
        if (!isRunning()) {
            throw new IllegalStateException("끝난 실행은 바꿀 수 없습니다: id=" + id + ", status=" + status);
        }
    }

    public Long id() {
        return id;
    }

    public JobType jobType() {
        return jobType;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public String scope() {
        return scope;
    }

    public JobRunStatus status() {
        return status;
    }

    public Instant leaseUntil() {
        return leaseUntil;
    }

    public String failureCode() {
        return failureCode;
    }

    public String failureDetail() {
        return failureDetail;
    }

    public String triggeredBy() {
        return triggeredBy;
    }

    public String reason() {
        return reason;
    }

    public String summary() {
        return summary;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public Instant finishedAt() {
        return finishedAt;
    }
}
