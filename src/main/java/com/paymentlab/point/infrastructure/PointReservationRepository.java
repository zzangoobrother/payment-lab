package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointReservation;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PointReservationRepository extends JpaRepository<PointReservation, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PointReservation e where e.legId = :legId")
    Optional<PointReservation> findByLegIdForUpdate(@Param("legId") long legId);
}
