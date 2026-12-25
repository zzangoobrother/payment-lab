package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 일별 체인의 영업일 행(4d 설계 5.2). 읽기 전용이며 행은 ScheduleDayRepository의 조건부 문장으로만 쓴다. 주기
 * lease가 단계 도중에 만료되면 두 주기가 같은 행을 읽고 쓸 수 있어, 읽어 둔 값을 고쳐 저장하면 늦게 온 주기가
 * 끝난 행을 되돌리거나 시도 횟수를 덮어쓴다.
 */
@Entity
@Table(name = "settlement_schedule_day")
public class ScheduleDay {

    @Id
    @Column(name = "business_date", nullable = false, updatable = false)
    private LocalDate businessDate;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16, updatable = false)
    private ScheduleDayStatus status;

    @Column(nullable = false, updatable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false, updatable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_attempt_at", updatable = false)
    private Instant lastAttemptAt;

    /** 마지막 시도에서 끝나지 않은 것의 요약. 외부 ID와 금액은 적지 않는다. */
    @Column(name = "last_detail", length = 1000, updatable = false)
    private String lastDetail;

    @Column(name = "opened_at", nullable = false, updatable = false)
    private Instant openedAt;

    @Column(name = "finished_at", updatable = false)
    private Instant finishedAt;

    protected ScheduleDay() {
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public ScheduleDayStatus status() {
        return status;
    }

    public int attempts() {
        return attempts;
    }

    public Instant nextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant lastAttemptAt() {
        return lastAttemptAt;
    }

    public String lastDetail() {
        return lastDetail;
    }

    public Instant openedAt() {
        return openedAt;
    }

    public Instant finishedAt() {
        return finishedAt;
    }
}
