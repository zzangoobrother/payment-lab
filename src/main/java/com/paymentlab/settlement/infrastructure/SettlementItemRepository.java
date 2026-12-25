package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementItem;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementItemRepository extends JpaRepository<SettlementItem, Long> {

    List<SettlementItem> findByRunIdOrderById(long runId);

    /** 조회용. */
    Page<SettlementItem> findByRunIdOrderById(long runId, Pageable pageable);

    /** 확정(CLOSED)한 회차의 그룹 항목. 확정 전 회차의 항목은 돌려주지 않는다. */
    @Query("select i from SettlementItem i, SettlementRun r where r.id = i.runId"
            + " and r.status = com.paymentlab.settlement.domain.SettlementRunStatus.CLOSED"
            + " and i.kind = com.paymentlab.settlement.domain.TargetKind.GROUP"
            + " and i.provider = :provider and i.payoutGroupId = :payoutGroupId")
    Optional<SettlementItem> findClosedGroupItem(@Param("provider") String provider,
            @Param("payoutGroupId") String payoutGroupId);

    Optional<SettlementItem> findByAdjustmentId(long adjustmentId);

    /** 포기(SettlementCloseAborter)만 부른다. 그 회차의 항목 행을 먼저 지워야 한다. */
    @Modifying(flushAutomatically = true)
    @Query("delete from SettlementItem i where i.runId = :runId")
    void deleteByRunId(@Param("runId") long runId);
}
