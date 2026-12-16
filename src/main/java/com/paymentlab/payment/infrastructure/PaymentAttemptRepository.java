package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentAttempt;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PaymentAttempt e where e.id = :id")
    Optional<PaymentAttempt> findForUpdateById(@Param("id") long id);

    /** 엔티티를 영속성 컨텍스트에 올리지 않고 소속 Leg ID만 읽는다. */
    @Query("select e.legId from PaymentAttempt e where e.id = :id")
    Optional<Long> findLegIdById(@Param("id") long id);
}
