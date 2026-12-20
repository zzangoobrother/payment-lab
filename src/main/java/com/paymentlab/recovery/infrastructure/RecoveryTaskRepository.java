package com.paymentlab.recovery.infrastructure;

import com.paymentlab.recovery.domain.RecoveryTask;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RecoveryTaskRepository
        extends JpaRepository<RecoveryTask, Long>, JpaSpecificationExecutor<RecoveryTask> {

    Optional<RecoveryTask> findByAttemptIdAndTaskType(long attemptId, String taskType);

    @Query("select t.id from RecoveryTask t where t.attemptId = :attemptId and t.taskType = :taskType")
    Optional<Long> findIdByAttemptIdAndTaskType(@Param("attemptId") long attemptId,
            @Param("taskType") String taskType);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from RecoveryTask t where t.id = :id")
    Optional<RecoveryTask> findForUpdateById(@Param("id") long id);

    /**
     * 실행 시각이 된 PENDING 작업 중 lease가 없거나 만료된 가장 이른 한 건을 잠가서 가져온다.
     * FOR UPDATE SKIP LOCKED이므로 반드시 트랜잭션 안에서 호출해야 하며, 다른 작업자가 잠근 행은 건너뛴다.
     */
    @Query(value = "SELECT * FROM recovery_task WHERE state = 'PENDING' AND next_run_at <= :now"
            + " AND (lease_until IS NULL OR lease_until < :now)"
            + " ORDER BY next_run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> claimNextDue(@Param("now") Instant now);

    /**
     * {@link #claimNextDue}와 같되 {@code excludedIds}의 작업은 후보에서 뺀다. 네이티브 쿼리는 빈 IN 목록을 받을 수 없으므로
     * 호출자는 목록이 비어 있지 않을 때만 이 메서드를 쓴다.
     */
    @Query(value = "SELECT * FROM recovery_task WHERE state = 'PENDING' AND next_run_at <= :now"
            + " AND (lease_until IS NULL OR lease_until < :now) AND id NOT IN (:excludedIds)"
            + " ORDER BY next_run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> claimNextDueExcluding(@Param("now") Instant now,
            @Param("excludedIds") Collection<Long> excludedIds);
}
