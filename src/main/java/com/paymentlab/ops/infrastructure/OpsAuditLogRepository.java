package com.paymentlab.ops.infrastructure;

import com.paymentlab.ops.domain.OpsAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OpsAuditLogRepository extends JpaRepository<OpsAuditLog, Long> {
}
