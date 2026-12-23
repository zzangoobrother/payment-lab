package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointReservationLot;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PointReservationLotRepository extends JpaRepository<PointReservationLot, Long> {

    List<PointReservationLot> findByReservationIdOrderByLotIdAsc(long reservationId);
}
