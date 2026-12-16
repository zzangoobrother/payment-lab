package com.paymentlab.shared.idempotency;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IdempotencyRequestRepository extends JpaRepository<IdempotencyRequest, Long> {

    Optional<IdempotencyRequest> findByClientScopeAndOperationAndIdemKey(
            String clientScope, String operation, String idemKey);
}
