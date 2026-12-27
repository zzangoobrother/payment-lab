package com.paymentlab.recovery.infrastructure;

import com.paymentlab.recovery.domain.RecoveryTask;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Limit;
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

    /** 잠금 없이 읽은 선점 후보. (sortedAt, id)는 다음 쪽을 읽는 경계이고, sortedAt은 각 조회의 정렬 키다. */
    record Candidate(long id, Instant sortedAt) {
    }

    /**
     * 결제사의 실행 시각이 된 작업 후보를 (afterRunAt, afterId) 뒤부터 읽는다. 잠그지 않는다.
     * 결제사를 거르려고 Attempt를 조인하므로 여기에 잠금을 걸면 Attempt와 남의 작업 행까지 잠긴다.
     * 결제사 이름은 바이트로 비교한다(앞의 비교는 인덱스용이다).
     */
    @Query("""
            select new com.paymentlab.recovery.infrastructure.RecoveryTaskRepository$Candidate(t.id, t.nextRunAt)
            from RecoveryTask t, PaymentAttempt a
            where a.id = t.attemptId
              and a.provider = :provider and collate(a.provider as utf8mb4_0900_bin) = :provider
              and t.state = com.paymentlab.recovery.domain.RecoveryTaskState.PENDING
              and t.nextRunAt <= :now and (t.leaseUntil is null or t.leaseUntil < :now)
              and (t.nextRunAt > :afterRunAt or (t.nextRunAt = :afterRunAt and t.id > :afterId))
            order by t.nextRunAt, t.id""")
    List<Candidate> findDueCandidates(@Param("provider") String provider, @Param("now") Instant now,
            @Param("afterRunAt") Instant afterRunAt, @Param("afterId") long afterId, Limit limit);

    /**
     * 정찰 대상(설계 5.3)을 (afterUpdatedAt, afterId) 뒤부터 마지막 확인({@code updated_at})이 오래된 순서로 읽는다.
     * 실행 시각이 아직 오지 않은 것만이다. 작업 유형과 시각 조건은 잠글 때도 다시 확인한다.
     */
    @Query("""
            select new com.paymentlab.recovery.infrastructure.RecoveryTaskRepository$Candidate(t.id, t.updatedAt)
            from RecoveryTask t, PaymentAttempt a
            where a.id = t.attemptId
              and a.provider = :provider and collate(a.provider as utf8mb4_0900_bin) = :provider
              and t.state = com.paymentlab.recovery.domain.RecoveryTaskState.PENDING
              and t.taskType in ('INQUIRE_AUTHORIZATION', 'INQUIRE_CANCELLATION')
              and t.lastOutcome = com.paymentlab.recovery.domain.RecoveryOutcome.NO_RESPONSE
              and t.applyFailureCount = 0 and (t.leaseUntil is null or t.leaseUntil < :now)
              and t.nextRunAt > :now
              and (t.updatedAt > :afterUpdatedAt or (t.updatedAt = :afterUpdatedAt and t.id > :afterId))
            order by t.updatedAt, t.id""")
    List<Candidate> findProbeCandidates(@Param("provider") String provider, @Param("now") Instant now,
            @Param("afterUpdatedAt") Instant afterUpdatedAt, @Param("afterId") long afterId, Limit limit);

    /** 잠금 없이 읽은 앞당기기 대상. updatedAt은 실패를 반영한 시각이다. */
    record PullTarget(long id, Instant updatedAt) {
    }

    /**
     * 결제사의 앞당기기 대상(설계 5.4)을 읽는다. 잠그지 않는다. 실패한 시각은 여기서 거르지 않는다.
     * 살아남을 확인한 뒤에 실패한 것이 남았는지도 알아야 하기 때문이다.
     */
    @Query("""
            select new com.paymentlab.recovery.infrastructure.RecoveryTaskRepository$PullTarget(t.id, t.updatedAt)
            from RecoveryTask t, PaymentAttempt a
            where a.id = t.attemptId
              and a.provider = :provider and collate(a.provider as utf8mb4_0900_bin) = :provider
              and t.state = com.paymentlab.recovery.domain.RecoveryTaskState.PENDING
              and t.taskType in ('INQUIRE_AUTHORIZATION', 'INQUIRE_CANCELLATION')
              and t.lastOutcome = com.paymentlab.recovery.domain.RecoveryOutcome.NO_RESPONSE
              and t.applyFailureCount = 0 and (t.leaseUntil is null or t.leaseUntil < :now)
              and t.nextRunAt > :now
            order by t.nextRunAt, t.id""")
    List<PullTarget> findPullTargets(@Param("provider") String provider, @Param("now") Instant now);

    /** 앞당길 작업 한 건을 조건을 다시 확인하며 잠근다. 조건이 바뀌었거나 다른 트랜잭션이 잠갔으면 빈 값. */
    @Query(value = "SELECT * FROM recovery_task WHERE id = :id AND state = 'PENDING'"
            + " AND task_type IN ('INQUIRE_AUTHORIZATION', 'INQUIRE_CANCELLATION')"
            + " AND last_outcome = 'NO_RESPONSE' AND apply_failure_count = 0"
            + " AND next_run_at > :now AND (lease_until IS NULL OR lease_until < :now)"
            + " AND updated_at < :aliveAt FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> lockPullTarget(@Param("id") long id, @Param("now") Instant now,
            @Param("aliveAt") Instant aliveAt);

    /** 후보 한 건을 선점 조건을 다시 확인하며 잠근다. 그 사이 조건이 바뀌었거나 다른 트랜잭션이 잠갔으면 빈 값. */
    @Query(value = "SELECT * FROM recovery_task WHERE id = :id AND state = 'PENDING' AND next_run_at <= :now"
            + " AND (lease_until IS NULL OR lease_until < :now) FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> lockDue(@Param("id") long id, @Param("now") Instant now);

    /** {@link #lockDue}와 같되 정찰 조건을 다시 확인한다. */
    @Query(value = "SELECT * FROM recovery_task WHERE id = :id AND state = 'PENDING'"
            + " AND task_type IN ('INQUIRE_AUTHORIZATION', 'INQUIRE_CANCELLATION')"
            + " AND last_outcome = 'NO_RESPONSE' AND apply_failure_count = 0 AND next_run_at > :now"
            + " AND (lease_until IS NULL OR lease_until < :now) FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> lockProbe(@Param("id") long id, @Param("now") Instant now);

    /**
     * 운영 루프는 쓰지 않는다. 테스트가 결제사를 가리지 않고 돌릴 때 쓴다.
     * 실행 시각이 된 PENDING 작업 중 lease가 없거나 만료된 가장 이른 한 건을 잠가서 가져온다.
     * FOR UPDATE SKIP LOCKED이므로 반드시 트랜잭션 안에서 호출해야 하며, 다른 작업자가 잠근 행은 건너뛴다.
     */
    @Query(value = "SELECT * FROM recovery_task WHERE state = 'PENDING' AND next_run_at <= :now"
            + " AND (lease_until IS NULL OR lease_until < :now)"
            + " ORDER BY next_run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> claimNextDue(@Param("now") Instant now);

    /**
     * 운영 루프는 쓰지 않는다. 테스트가 결제사를 가리지 않고 돌릴 때 쓴다.
     * {@link #claimNextDue}와 같되 {@code excludedIds}의 작업은 후보에서 뺀다. 네이티브 쿼리는 빈 IN 목록을 받을 수 없으므로
     * 호출자는 목록이 비어 있지 않을 때만 이 메서드를 쓴다.
     */
    @Query(value = "SELECT * FROM recovery_task WHERE state = 'PENDING' AND next_run_at <= :now"
            + " AND (lease_until IS NULL OR lease_until < :now) AND id NOT IN (:excludedIds)"
            + " ORDER BY next_run_at, id LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<RecoveryTask> claimNextDueExcluding(@Param("now") Instant now,
            @Param("excludedIds") Collection<Long> excludedIds);
}
