package com.paymentlab.settlement.domain;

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
import java.util.Objects;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 대사 이슈(설계 5.7). (stage, sourceRef, issueType)로 하나이며 지우지 않는다.
 * firstSeenAt과 businessDate는 처음 발견한 때의 값을 유지한다.
 */
@Entity
@Table(name = "reconciliation_issue")
public class ReconciliationIssue {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private IssueStage stage;

    @Column(name = "source_ref", nullable = false, length = 400)
    private String sourceRef;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "issue_type", nullable = false, length = 40)
    private IssueType issueType;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private IssueStatus status;

    @Column(name = "expected_amount")
    private Long expectedAmount;

    @Column(name = "actual_amount")
    private Long actualAmount;

    /** actual − expected. 둘 중 하나라도 없거나 차이가 long 범위를 넘으면 null. */
    @Column
    private Long difference;

    @Column(length = 16)
    private String provider;

    @Column(name = "payment_id")
    private Long paymentId;

    @Column(name = "business_date", nullable = false)
    private LocalDate businessDate;

    @Column(length = 500)
    private String detail;

    @Column(name = "first_seen_at", nullable = false)
    private Instant firstSeenAt;

    @Column(name = "last_seen_at", nullable = false)
    private Instant lastSeenAt;

    /** 마지막으로 OPEN이 된 시각(5b 설계 5.8). WAITING이거나 V14 전부터 OPEN이던 이슈는 null. */
    @Column(name = "opened_at")
    private Instant openedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "resolution_ref", length = 400)
    private String resolutionRef;

    @Version
    @Column(nullable = false)
    private long version;

    protected ReconciliationIssue() {
    }

    private ReconciliationIssue(IssueStage stage, String sourceRef, IssueType issueType, LocalDate businessDate) {
        this.stage = stage;
        this.sourceRef = sourceRef;
        this.issueType = issueType;
        this.businessDate = businessDate;
    }

    public static ReconciliationIssue raise(IssueStage stage, String sourceRef, IssueType issueType,
            Verdict.Raise verdict, LocalDate businessDate, Instant now) {
        ReconciliationIssue issue = new ReconciliationIssue(stage, sourceRef, issueType, businessDate);
        issue.observe(verdict, now);
        issue.firstSeenAt = issue.lastSeenAt;
        return issue;
    }

    /**
     * 다시 발견했다. 상태와 근거를 그때의 값으로 바꾸고, 해소된 이슈였으면 해소 기록을 비운다.
     * 수동 종결한 이슈는 예상·실제 금액이 그대로면 마지막으로 본 시각만 바꾸고, 금액이 달라지면 다시 연다.
     */
    public void observe(Verdict.Raise verdict, Instant now) {
        if (status == IssueStatus.CLOSED && Objects.equals(expectedAmount, verdict.expectedAmount())
                && Objects.equals(actualAmount, verdict.actualAmount())) {
            lastSeenAt = truncate(now);
            return;
        }
        // 상태를 바꾸기 전의 상태로 판단한다. OPEN이 이어지면 그대로 둔다
        if (verdict.status() != IssueStatus.OPEN) {
            openedAt = null;
        } else if (status != IssueStatus.OPEN) {
            openedAt = truncate(now);
        }
        status = verdict.status();
        expectedAmount = verdict.expectedAmount();
        actualAmount = verdict.actualAmount();
        difference = differenceOf(expectedAmount, actualAmount);
        detail = verdict.detail();
        provider = verdict.provider();
        paymentId = verdict.paymentId();
        lastSeenAt = truncate(now);
        resolvedAt = null;
        resolutionRef = null;
    }

    /**
     * OPEN 이슈를 사람이 종결한다(4c 설계 5.6). 금액과 근거는 그대로 둔다.
     *
     * @param closureRef 종결 기록을 가리키는 source_ref
     */
    public void closeManually(String closureRef, Instant now) {
        if (status != IssueStatus.OPEN) {
            throw new IllegalStateException("OPEN 이슈만 종결할 수 있습니다: " + status);
        }
        this.status = IssueStatus.CLOSED;
        this.resolvedAt = truncate(now);
        this.resolutionRef = closureRef;
    }

    /** WAITING, OPEN일 때만 RESOLVED로 바꾼다. 이미 해소됐거나 수동 종결한 이슈의 기록은 그대로 둔다. */
    public void resolve(String resolutionRef, Instant now) {
        if (!status.isUnresolved()) {
            return;
        }
        this.status = IssueStatus.RESOLVED;
        this.resolvedAt = truncate(now);
        this.resolutionRef = resolutionRef;
    }

    /** 넘친 값을 틀린 값으로 저장하지 않도록 차이를 비운다(설계 5.7 "넘침"). */
    private static Long differenceOf(Long expected, Long actual) {
        if (expected == null || actual == null) {
            return null;
        }
        try {
            return Math.subtractExact(actual, expected);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static Instant truncate(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS);
    }

    public Long id() {
        return id;
    }

    public IssueStage stage() {
        return stage;
    }

    public String sourceRef() {
        return sourceRef;
    }

    public IssueType issueType() {
        return issueType;
    }

    public IssueStatus status() {
        return status;
    }

    public Long expectedAmount() {
        return expectedAmount;
    }

    public Long actualAmount() {
        return actualAmount;
    }

    public Long difference() {
        return difference;
    }

    public String provider() {
        return provider;
    }

    public Long paymentId() {
        return paymentId;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public String detail() {
        return detail;
    }

    public Instant firstSeenAt() {
        return firstSeenAt;
    }

    public Instant lastSeenAt() {
        return lastSeenAt;
    }

    public Instant openedAt() {
        return openedAt;
    }

    public Instant resolvedAt() {
        return resolvedAt;
    }

    public String resolutionRef() {
        return resolutionRef;
    }
}
