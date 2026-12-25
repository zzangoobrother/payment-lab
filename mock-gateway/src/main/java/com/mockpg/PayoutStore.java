package com.mockpg;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 영업일 닫기(mock_settlement_close)와 지급 그룹(mock_payout_group).
 * 접수는 닫힘 행을 공유 잠금으로, 닫기는 배타 잠금으로 잡아 직렬화한다. 접수끼리는 서로 막지 않는다.
 */
@Component
public class PayoutStore {

    /** 닫힌 지급 그룹 하나. */
    public record PayoutGroup(String payoutGroupId, String merchantId, LocalDate expectedDate, long netAmount,
            long feeAmount) {
    }

    private record OpenGroup(String payoutGroupId, LocalDate acquisitionDate, BigInteger grossAmount) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MockClock clock;
    private final PayoutPolicy policy;
    private final String providerId;

    public PayoutStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, MockClock clock,
            PayoutPolicy policy, @Value("${mockpg.provider-id:A}") String providerId) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
        this.policy = policy;
        this.providerId = providerId;
    }

    /** 마지막으로 닫힌 영업일을 공유 잠금으로 읽는다. 호출자의 트랜잭션이 끝날 때까지 닫기가 기다린다. 없으면 null이다. */
    public LocalDate lockClosedThroughShared() {
        return jdbc.queryForObject(
                "SELECT closed_through FROM mock_settlement_close WHERE id = 1 FOR SHARE", LocalDate.class);
    }

    /** 호출자의 트랜잭션 안에서 (가맹점, 매입 영업일)의 그룹 ID를 찾거나 만든다. */
    public String groupId(String merchantId, LocalDate acquisitionDate) {
        String select = """
                SELECT payout_group_id FROM mock_payout_group WHERE merchant_id = ? AND acquisition_date = ?
                """;
        List<String> found = jdbc.queryForList(select, String.class, merchantId, acquisitionDate);
        if (!found.isEmpty()) {
            return found.getFirst();
        }
        // 다른 접수가 같은 그룹을 먼저 만들었으면 그 행을 그대로 둔다
        jdbc.update("""
                INSERT INTO mock_payout_group (payout_group_id, merchant_id, acquisition_date) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE payout_group_id = payout_group_id
                """, providerId + "-PG-" + UUID.randomUUID(), merchantId, acquisitionDate);
        // 호출자의 격리 수준과 무관하게 방금 커밋된 상대의 행이 보이도록 잠금 읽기를 한다
        return jdbc.queryForObject(select + " FOR SHARE", String.class, merchantId, acquisitionDate);
    }

    /**
     * businessDate 이하를 닫고 그 그룹들의 금액과 지급 예정일을 확정한다. 이미 닫혔으면 아무것도 바꾸지 않는다.
     * 그룹의 합산이나 하루의 지급 순액 합이 long을 넘으면 ArithmeticException으로 롤백한다.
     */
    public void close(LocalDate businessDate) {
        tx.executeWithoutResult(status -> {
            LocalDate closed = jdbc.queryForObject(
                    "SELECT closed_through FROM mock_settlement_close WHERE id = 1 FOR UPDATE", LocalDate.class);
            if (closed != null && !closed.isBefore(businessDate)) {
                return;
            }
            List<OpenGroup> groups = jdbc.query("""
                    SELECT g.payout_group_id, g.acquisition_date,
                        COALESCE(SUM(CASE a.kind WHEN 'PURCHASE' THEN a.amount ELSE -a.amount END), 0) AS gross
                    FROM mock_payout_group g
                    LEFT JOIN mock_acquisition a
                        ON a.payout_group_id = g.payout_group_id AND a.result_status = 'ACQUIRED'
                    WHERE g.closed_at IS NULL AND g.acquisition_date <= ?
                    GROUP BY g.payout_group_id, g.acquisition_date
                    """, (rs, i) -> new OpenGroup(rs.getString("payout_group_id"),
                            rs.getObject("acquisition_date", LocalDate.class),
                            rs.getBigDecimal("gross").toBigIntegerExact()), businessDate);
            LocalDateTime closedAt = LocalDateTime.ofInstant(clock.now().truncatedTo(ChronoUnit.MICROS),
                    ZoneOffset.UTC);
            Map<LocalDate, BigInteger> netSums = new HashMap<>();
            for (OpenGroup group : groups) {
                long gross = group.grossAmount().longValueExact();
                long fee = policy.feeOf(gross);
                long net = Math.subtractExact(gross, fee);
                netSums.merge(group.acquisitionDate(), BigInteger.valueOf(net), BigInteger::add);
                jdbc.update("""
                        UPDATE mock_payout_group
                        SET gross_amount = ?, fee_amount = ?, net_amount = ?, expected_date = ?, closed_at = ?
                        WHERE payout_group_id = ?
                        """, gross, fee, net, policy.expectedDate(group.acquisitionDate()), closedAt,
                        group.payoutGroupId());
            }
            // 파일의 꼬리행 합계가 넘치는 영업일은 닫지 않는다
            netSums.values().forEach(BigInteger::longValueExact);
            jdbc.update("UPDATE mock_settlement_close SET closed_through = ? WHERE id = 1", businessDate);
        });
    }

    public LocalDate closedThrough() {
        return jdbc.queryForObject("SELECT closed_through FROM mock_settlement_close WHERE id = 1", LocalDate.class);
    }

    /** 그 영업일의 닫힌 그룹을 payoutGroupId 순으로 돌려준다. */
    public List<PayoutGroup> closedGroups(LocalDate acquisitionDate) {
        return jdbc.query("""
                SELECT payout_group_id, merchant_id, expected_date, net_amount, fee_amount FROM mock_payout_group
                WHERE acquisition_date = ? AND closed_at IS NOT NULL
                ORDER BY payout_group_id
                """, (rs, i) -> new PayoutGroup(rs.getString("payout_group_id"), rs.getString("merchant_id"),
                        rs.getObject("expected_date", LocalDate.class), rs.getLong("net_amount"),
                        rs.getLong("fee_amount")), acquisitionDate);
    }

    public void reset() {
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE mock_settlement_close SET closed_through = NULL WHERE id = 1");
            jdbc.update("DELETE FROM mock_payout_group");
        });
    }
}
