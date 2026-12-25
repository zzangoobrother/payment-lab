package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementAdjustment;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SettlementAdjustmentRepository extends JpaRepository<SettlementAdjustment, Long> {

    Optional<SettlementAdjustment> findByAdjustmentRef(String adjustmentRef);
}
