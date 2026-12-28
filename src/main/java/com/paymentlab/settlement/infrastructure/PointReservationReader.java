package com.paymentlab.settlement.infrastructure;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 포인트 예약을 잠금 없이 읽기만 한다. */
@Repository
public class PointReservationReader {

    private final JdbcTemplate jdbcTemplate;

    public PointReservationReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 이상 예약 하나. */
    public record Orphan(long reservationId, long paymentId) {
    }

    /** POINT Leg는 FAILED인데 예약이 HELD인 것. 식별 조건은 docs/operations.md "포인트 이상 예약 대조"의 SQL과 같다. */
    public List<Orphan> findOrphans() {
        return jdbcTemplate.query("""
                SELECT r.id AS reservation_id, l.payment_id
                FROM point_reservation r
                JOIN payment_leg l ON l.id = r.leg_id
                JOIN payment p ON p.id = l.payment_id
                WHERE r.status = 'HELD' AND l.status = 'FAILED'
                ORDER BY r.id""",
                (rs, rowNum) -> new Orphan(rs.getLong("reservation_id"), rs.getLong("payment_id")));
    }
}
