package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentEntry;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentEntryRepository extends JpaRepository<PaymentEntry, Long> {

    long countByLegId(long legId);
}
