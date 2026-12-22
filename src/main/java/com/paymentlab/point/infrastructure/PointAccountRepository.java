package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointAccount;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PointAccountRepository extends JpaRepository<PointAccount, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PointAccount e where e.memberId = :memberId")
    Optional<PointAccount> findForUpdate(@Param("memberId") long memberId);
}
