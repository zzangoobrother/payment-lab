package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementRunRepository extends JpaRepository<SettlementRun, Long> {

    /** 끝나지 않은 회차. 유일 제약으로 많아야 하나다. */
    @Query("select r from SettlementRun r"
            + " where r.status = com.paymentlab.settlement.domain.SettlementRunStatus.PREPARED")
    Optional<SettlementRun> findPrepared();

    /** 조회용. null인 조건은 적용하지 않으며 id 내림차순이다. */
    @Query("select r from SettlementRun r"
            + " where (:businessDate is null or r.businessDate = :businessDate)"
            + " and (:status is null or r.status = :status)"
            + " order by r.id desc")
    Page<SettlementRun> search(@Param("businessDate") LocalDate businessDate,
            @Param("status") SettlementRunStatus status, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from SettlementRun r where r.id = :id")
    Optional<SettlementRun> findForUpdateById(@Param("id") long id);

    /** 그 영업일의 가장 큰 회차 번호. 없으면 0. 포기한 회차도 센다(번호는 다시 쓰지 않는다). */
    @Query("select coalesce(max(r.revision), 0) from SettlementRun r where r.businessDate = :businessDate")
    int maxRevision(@Param("businessDate") LocalDate businessDate);
}
