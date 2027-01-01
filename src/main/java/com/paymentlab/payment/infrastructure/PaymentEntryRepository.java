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

    /** 취소 건 하나가 이 Leg에 남긴 취소 원장. Leg·취소 건당 하나다(uk_payment_entry_leg_action_cancel). */
    @Query("select e from PaymentEntry e where e.legId = :legId and e.action = 'CANCEL' and e.cancelId = :cancelId")
    Optional<PaymentEntry> findCancellation(@Param("legId") long legId, @Param("cancelId") long cancelId);

    /** Leg의 CANCEL 원장 합. 원장이 없으면 0이다. */
    @Query(value = "SELECT CAST(COALESCE(SUM(amount), 0) AS SIGNED) FROM payment_entry"
            + " WHERE leg_id = :legId AND action = 'CANCEL'", nativeQuery = true)
    long sumCanceled(@Param("legId") long legId);
}
