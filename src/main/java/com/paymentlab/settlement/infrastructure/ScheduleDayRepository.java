package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.ScheduleDay;
import com.paymentlab.settlement.domain.ScheduleDayStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * 일별 체인의 영업일 행. 엔티티를 저장하지 못하도록 저장 메서드가 없는 Repository를 잇는다. 쓰기는 모두 조건을 단
 * 한 문장이며 바뀐 행 수(0 또는 1)를 돌려준다. 0은 다른 주기가 먼저 썼다는 뜻이고 호출자는 아무것도 하지 않는다.
 * 시도의 결과를 쓰는 셋(retryLater, lookAgainAt, finish)은 읽은 시도 횟수와 상태를, expire는 상태만 본다.
 * 넘기는 시각은 마이크로초로 잘라 넘긴다(컬럼이 DATETIME(6)이다).
 */
public interface ScheduleDayRepository extends Repository<ScheduleDay, LocalDate> {

    Optional<ScheduleDay> findById(LocalDate businessDate);

    boolean existsById(LocalDate businessDate);

    /** 다시 볼 때가 된 OPEN 영업일. 영업일 순이다. */
    @Query("select d from ScheduleDay d"
            + " where d.status = com.paymentlab.settlement.domain.ScheduleDayStatus.OPEN"
            + " and d.nextAttemptAt <= :now order by d.businessDate")
    List<ScheduleDay> findDue(@Param("now") Instant now);

    @Query("select d.businessDate from ScheduleDay d"
            + " where d.status = com.paymentlab.settlement.domain.ScheduleDayStatus.OPEN"
            + " and d.businessDate < :businessDate order by d.businessDate")
    List<LocalDate> findOpenDatesBefore(@Param("businessDate") LocalDate businessDate);

    /** 조회용. null인 조건은 적용하지 않으며 영업일 내림차순이다. */
    @Query("select d from ScheduleDay d"
            + " where (:status is null or d.status = :status)"
            + " and (:from is null or d.businessDate >= :from)"
            + " and (:to is null or d.businessDate <= :to)"
            + " order by d.businessDate desc")
    Page<ScheduleDay> search(@Param("status") ScheduleDayStatus status, @Param("from") LocalDate from,
            @Param("to") LocalDate to, Pageable pageable);

    /** 행이 이미 있으면 0이다. */
    @Transactional
    @Modifying
    @Query(value = "INSERT IGNORE INTO settlement_schedule_day"
            + " (business_date, status, attempts, next_attempt_at, opened_at)"
            + " VALUES (:businessDate, 'OPEN', 0, :now, :now)", nativeQuery = true)
    int openIfAbsent(@Param("businessDate") LocalDate businessDate, @Param("now") Instant now);

    /** 시도 횟수를 올린다. 읽은 뒤에 다른 주기가 올렸으면 0이다. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE settlement_schedule_day SET attempts = :seenAttempts + 1,"
            + " next_attempt_at = :nextAttemptAt, last_attempt_at = :now, last_detail = :detail"
            + " WHERE business_date = :businessDate AND status = 'OPEN' AND attempts = :seenAttempts",
            nativeQuery = true)
    int retryLater(@Param("businessDate") LocalDate businessDate, @Param("seenAttempts") int seenAttempts,
            @Param("now") Instant now, @Param("nextAttemptAt") Instant nextAttemptAt, @Param("detail") String detail);

    /** 시도 횟수를 올리지 않고 다음 시각만 미룬다. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE settlement_schedule_day SET next_attempt_at = :nextAttemptAt, last_attempt_at = :now"
            + " WHERE business_date = :businessDate AND status = 'OPEN' AND attempts = :seenAttempts",
            nativeQuery = true)
    int lookAgainAt(@Param("businessDate") LocalDate businessDate, @Param("seenAttempts") int seenAttempts,
            @Param("now") Instant now, @Param("nextAttemptAt") Instant nextAttemptAt);

    /** DONE으로 끝낸다. 앞선 시도의 실패 요약은 남기지 않는다. 읽은 뒤에 다른 주기가 시도 횟수를 올렸으면 0이다. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE settlement_schedule_day SET status = 'DONE', finished_at = :now, last_attempt_at = :now,"
            + " last_detail = NULL WHERE business_date = :businessDate AND status = 'OPEN'"
            + " AND attempts = :seenAttempts", nativeQuery = true)
    int finish(@Param("businessDate") LocalDate businessDate, @Param("seenAttempts") int seenAttempts,
            @Param("now") Instant now);

    /** EXPIRED로 끝낸다. 왜 끝나지 못했는지 남도록 요약은 그대로 둔다. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE settlement_schedule_day SET status = 'EXPIRED', finished_at = :now"
            + " WHERE business_date = :businessDate AND status = 'OPEN'", nativeQuery = true)
    int expire(@Param("businessDate") LocalDate businessDate, @Param("now") Instant now);
}
