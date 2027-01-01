package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentEntry;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentEntryRepository extends JpaRepository<PaymentEntry, Long> {

    long countByLegId(long legId);

    /** Leg의 승인 원장. 취소 원장과 달리 Leg당 하나다(chk_payment_entry_authorize_cancel, uk_payment_entry_leg_action_cancel). */
    @Query("select e from PaymentEntry e where e.legId = :legId and e.action = 'AUTHORIZE'")
    Optional<PaymentEntry> findAuthorization(@Param("legId") long legId);
}
