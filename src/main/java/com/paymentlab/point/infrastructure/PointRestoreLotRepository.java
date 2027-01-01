package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointRestoreLot;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PointRestoreLotRepository extends JpaRepository<PointRestoreLot, Long> {

    List<PointRestoreLot> findByCancelId(long cancelId);
}
