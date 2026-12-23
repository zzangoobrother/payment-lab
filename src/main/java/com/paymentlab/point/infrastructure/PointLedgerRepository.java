package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointLedgerAction;
import com.paymentlab.point.domain.PointLedgerEntry;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PointLedgerRepository extends JpaRepository<PointLedgerEntry, Long> {

    /** (ref_type, ref_id, action)은 유일하다. */
    Optional<PointLedgerEntry> findByRefTypeAndRefIdAndAction(String refType, String refId, PointLedgerAction action);
}
