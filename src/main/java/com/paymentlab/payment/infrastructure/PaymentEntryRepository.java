package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentEntry;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentEntryRepository extends JpaRepository<PaymentEntry, Long> {

    long countByLegId(long legId);

    /** Leg당 action별 원장은 하나다(uk_payment_entry_leg_action). */
    Optional<PaymentEntry> findByLegIdAndAction(long legId, String action);
}
