package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.TargetDisposition;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SettlementRunTargetRepository extends JpaRepository<SettlementRunTarget, Long> {

    List<SettlementRunTarget> findByRunIdOrderById(long runId);

    long countByRunIdAndDispositionAndProcessed(long runId, TargetDisposition disposition, boolean processed);
}
