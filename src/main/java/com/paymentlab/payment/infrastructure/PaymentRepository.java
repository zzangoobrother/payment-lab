package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.Payment;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Payment e where e.id = :id")
    Optional<Payment> findForUpdateById(@Param("id") long id);

    /** Payment와 Leg를 단일 JOIN으로 읽는다. Leg는 id 순서로 정렬한다. */
    @Query("""
            select new com.paymentlab.payment.infrastructure.PaymentLegRow(
                p.id, p.status, p.amount, p.updatedAt, l.method, l.amount, l.status)
            from Payment p join PaymentLeg l on l.paymentId = p.id
            where p.id = :id
            order by l.id""")
    List<PaymentLegRow> findViewRows(@Param("id") long id);
}
