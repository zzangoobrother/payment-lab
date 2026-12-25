package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.TargetDisposition;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementRunTargetRepository extends JpaRepository<SettlementRunTarget, Long> {

    List<SettlementRunTarget> findByRunIdOrderById(long runId);

    long countByRunIdAndDispositionAndProcessed(long runId, TargetDisposition disposition, boolean processed);

    /** 아직 처리하지 않은 포함 대상. 그룹 대상이 먼저이고 그 안에서 source_ref의 바이트 순이다(컬럼 정렬). */
    @Query("select t from SettlementRunTarget t where t.runId = :runId and t.processed = false"
            + " and t.disposition = com.paymentlab.settlement.domain.TargetDisposition.INCLUDED"
            + " order by case when t.kind = com.paymentlab.settlement.domain.TargetKind.GROUP then 0 else 1 end,"
            + " t.sourceRef")
    List<SettlementRunTarget> findNextUnprocessed(@Param("runId") long runId, Pageable limit);
}
