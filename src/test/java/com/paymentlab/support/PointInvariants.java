package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** 포인트 잔액 불변식(I-04, 설계 5.1) 검사 도우미. 계정 행이 없는 회원은 잔액 0으로 본다. */
public final class PointInvariants {

    private PointInvariants() {
    }

    /** 네 등식의 양변과 사용 가능 잔액. */
    public record Totals(long balance, long reserved, long ledgerDelta, long heldAmount, long lotRemaining,
            long lotReserved) {

        public long available() {
            return balance - reserved;
        }
    }

    /** 회원의 포인트 행 전체와 등식 결과. isEqualTo로 "아무것도 바뀌지 않았음"을 확인한다. */
    public record Snapshot(List<Map<String, Object>> accounts, List<Map<String, Object>> lots,
            List<Map<String, Object>> ledger, List<Map<String, Object>> reservations,
            List<Map<String, Object>> reservationLots, List<Map<String, Object>> restoreLots, Totals totals) {
    }

    public static void check(JdbcTemplate jdbcTemplate, long memberId) {
        Totals totals = totals(jdbcTemplate, memberId);
        assertThat(totals.balance()).as("balance = Σ ledger.delta").isEqualTo(totals.ledgerDelta());
        assertThat(totals.reserved()).as("reserved = Σ HELD 예약 amount").isEqualTo(totals.heldAmount());
        assertThat(totals.lotRemaining()).as("Σ lot.remaining = balance").isEqualTo(totals.balance());
        assertThat(totals.lotReserved()).as("Σ lot.reserved = reserved").isEqualTo(totals.reserved());
        assertThat(totals.available()).as("available ≥ 0").isNotNegative();
    }

    public static Snapshot snapshot(JdbcTemplate jdbcTemplate, long memberId) {
        return new Snapshot(
                rows(jdbcTemplate, "SELECT * FROM point_account WHERE member_id = ?", memberId),
                rows(jdbcTemplate, "SELECT * FROM point_lot WHERE member_id = ? ORDER BY id", memberId),
                rows(jdbcTemplate, "SELECT * FROM point_ledger WHERE member_id = ? ORDER BY id", memberId),
                rows(jdbcTemplate, "SELECT * FROM point_reservation WHERE member_id = ? ORDER BY id", memberId),
                rows(jdbcTemplate, "SELECT rl.* FROM point_reservation_lot rl"
                        + " JOIN point_reservation r ON r.id = rl.reservation_id"
                        + " WHERE r.member_id = ? ORDER BY rl.id", memberId),
                rows(jdbcTemplate, "SELECT x.* FROM point_restore_lot x"
                        + " JOIN point_reservation_lot rl ON rl.id = x.reservation_lot_id"
                        + " JOIN point_reservation r ON r.id = rl.reservation_id"
                        + " WHERE r.member_id = ? ORDER BY x.id", memberId),
                totals(jdbcTemplate, memberId));
    }

    private static List<Map<String, Object>> rows(JdbcTemplate jdbcTemplate, String sql, long memberId) {
        return jdbcTemplate.queryForList(sql, memberId);
    }

    private static Totals totals(JdbcTemplate jdbcTemplate, long memberId) {
        return new Totals(
                number(jdbcTemplate, "SELECT COALESCE(SUM(balance), 0) FROM point_account WHERE member_id = ?",
                        memberId),
                number(jdbcTemplate, "SELECT COALESCE(SUM(reserved), 0) FROM point_account WHERE member_id = ?",
                        memberId),
                number(jdbcTemplate, "SELECT COALESCE(SUM(delta), 0) FROM point_ledger WHERE member_id = ?",
                        memberId),
                number(jdbcTemplate, "SELECT COALESCE(SUM(amount), 0) FROM point_reservation"
                        + " WHERE member_id = ? AND status = 'HELD'", memberId),
                number(jdbcTemplate, "SELECT COALESCE(SUM(remaining), 0) FROM point_lot WHERE member_id = ?",
                        memberId),
                number(jdbcTemplate, "SELECT COALESCE(SUM(reserved), 0) FROM point_lot WHERE member_id = ?",
                        memberId));
    }

    private static long number(JdbcTemplate jdbcTemplate, String sql, long memberId) {
        return jdbcTemplate.queryForObject(sql, Long.class, memberId);
    }
}
