package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementJobRun;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementJobRunRepository extends JpaRepository<SettlementJobRun, Long> {

    /** 작업 시작을 직렬화하는 잠금 행을 잠근다. 트랜잭션 안에서 가장 먼저 호출한다. */
    @Query(value = "SELECT id FROM settlement_job_lock WHERE id = 1 FOR UPDATE", nativeQuery = true)
    int lockJobStart();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from SettlementJobRun r where r.id = :id")
    Optional<SettlementJobRun> findForUpdateById(@Param("id") long id);

    /**
     * lease가 지난 RUNNING 실행의 id. 엔티티가 아니라 id만 읽는다. 영속성 컨텍스트에 먼저 올라가면
     * 뒤의 잠금 읽기가 최신 값으로 갱신되지 않기 때문이다.
     */
    @Query("select r.id from SettlementJobRun r"
            + " where r.status = com.paymentlab.settlement.domain.JobRunStatus.RUNNING and r.leaseUntil <= :now"
            + " order by r.id")
    List<Long> findExpiredRunningIds(@Param("now") Instant now);

    List<SettlementJobRun> findByStatus(JobRunStatus status);

    /** 조회용. null인 조건은 적용하지 않으며 최근에 시작한 순이다. */
    @Query("select r from SettlementJobRun r"
            + " where (:jobType is null or r.jobType = :jobType)"
            + " and (:businessDate is null or r.businessDate = :businessDate)"
            + " and (:status is null or r.status = :status)"
            + " and (:triggeredBy is null or r.triggeredBy = :triggeredBy)"
            + " order by r.startedAt desc, r.id desc")
    Page<SettlementJobRun> search(@Param("jobType") JobType jobType, @Param("businessDate") LocalDate businessDate,
            @Param("status") JobRunStatus status, @Param("triggeredBy") String triggeredBy, Pageable pageable);

    /** 가장 최근에 성공한 실행의 시작 시각. */
    @Query("select max(r.startedAt) from SettlementJobRun r"
            + " where r.jobType = :type and r.status = com.paymentlab.settlement.domain.JobRunStatus.SUCCEEDED")
    Optional<Instant> lastSuccessfulStart(@Param("type") JobType type);
}
