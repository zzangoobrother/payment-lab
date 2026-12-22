package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointLedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PointLedgerRepository extends JpaRepository<PointLedgerEntry, Long> {
}
