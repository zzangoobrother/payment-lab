package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentLeg;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentLegRepository extends JpaRepository<PaymentLeg, Long> {

    List<PaymentLeg> findByPaymentIdOrderByIdAsc(long paymentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PaymentLeg e where e.id = :id")
    Optional<PaymentLeg> findForUpdateById(@Param("id") long id);

    /** 엔티티를 영속성 컨텍스트에 올리지 않고 소속 Payment ID만 읽는다. */
    @Query("select e.paymentId from PaymentLeg e where e.id = :id")
    Optional<Long> findPaymentIdById(@Param("id") long id);
}
