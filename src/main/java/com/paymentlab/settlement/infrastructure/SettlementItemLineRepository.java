package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementItemLine;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SettlementItemLineRepository extends JpaRepository<SettlementItemLine, Long> {

    List<SettlementItemLine> findByItemIdInOrderById(Collection<Long> itemIds);

    Optional<SettlementItemLine> findByItemIdAndExternalAcquisitionId(long itemId, String externalAcquisitionId);
}
