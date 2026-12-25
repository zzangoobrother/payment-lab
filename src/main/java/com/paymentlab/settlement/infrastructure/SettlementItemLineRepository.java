package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementItemLine;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementItemLineRepository extends JpaRepository<SettlementItemLine, Long> {

    List<SettlementItemLine> findByItemIdInOrderById(Collection<Long> itemIds);

    Optional<SettlementItemLine> findByItemIdAndExternalAcquisitionId(long itemId, String externalAcquisitionId);

    /** 포기(SettlementCloseAborter)만 부른다. */
    @Modifying(flushAutomatically = true)
    @Query("delete from SettlementItemLine l where l.itemId in"
            + " (select i.id from SettlementItem i where i.runId = :runId)")
    void deleteByRunId(@Param("runId") long runId);
}
