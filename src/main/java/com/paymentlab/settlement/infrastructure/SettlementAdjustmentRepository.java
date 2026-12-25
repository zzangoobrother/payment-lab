package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementAdjustment;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SettlementAdjustmentRepository extends JpaRepository<SettlementAdjustment, Long> {

    Optional<SettlementAdjustment> findByAdjustmentRef(String adjustmentRef);

    /** 최근에 기록한 것부터. */
    Page<SettlementAdjustment> findByTargetItemIdOrderByIdDesc(long targetItemId, Pageable pageable);

    Page<SettlementAdjustment> findAllByOrderByIdDesc(Pageable pageable);

    /** 어느 항목에도 들어가지 않은 조정. adjustment_ref의 바이트 순이다(컬럼 정렬이 utf8mb4_0900_bin). */
    @Query(value = """
            SELECT a.* FROM settlement_adjustment a
            WHERE NOT EXISTS (SELECT 1 FROM settlement_item i WHERE i.adjustment_id = a.id)
            ORDER BY a.adjustment_ref""", nativeQuery = true)
    List<SettlementAdjustment> findPending();
}
