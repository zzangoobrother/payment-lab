package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.RetryIntervals;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 일별 체인의 주기 lease와 미완료 회차 이어 가기의 재시도 상태(4d 설계 5.2, 5.4). 행은 하나뿐이고 호출마다 짧은
 * 트랜잭션이다. 재시도 상태는 회차 ID로 묶여 있어, 없어진 회차의 값이 남아 있어도 다른 회차에 적용되지 않는다.
 * 넘기는 시각은 마이크로초로 잘라 넘긴다.
 */
@Repository
public class ScheduleStateRepository {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;

    public ScheduleStateRepository(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
    }

    /** lease가 비었거나 만료됐거나 자신의 것이면 잡는다. */
    public boolean acquireLease(String owner, Instant now, Instant until) {
        return tx.execute(status -> jdbcTemplate.update("""
                UPDATE settlement_schedule_state SET lease_owner = ?, lease_until = ?
                WHERE id = 1 AND (lease_until IS NULL OR lease_until <= ? OR lease_owner = ?)""",
                owner, utc(until), utc(now), owner) == 1);
    }

    /**
     * 다른 주기가 가져간 lease는 건드리지 않는다. 만료됐어도 아무도 가져가지 않았으면 연장한다.
     *
     * @return 자신의 lease를 연장했으면 true
     */
    public boolean extendLease(String owner, Instant until) {
        return tx.execute(status -> jdbcTemplate.update(
                "UPDATE settlement_schedule_state SET lease_until = ? WHERE id = 1 AND lease_owner = ?",
                utc(until), owner) == 1);
    }

    public void releaseLease(String owner) {
        tx.executeWithoutResult(status -> jdbcTemplate.update("""
                UPDATE settlement_schedule_state SET lease_owner = NULL, lease_until = NULL
                WHERE id = 1 AND lease_owner = ?""", owner));
    }

    /** 저장된 재시도 상태가 그 회차의 것일 때만 값이 있다. */
    public Optional<Instant> resumeNextAt(long settlementRunId) {
        List<LocalDateTime> found = tx.execute(status -> jdbcTemplate.query("""
                SELECT resume_next_at FROM settlement_schedule_state
                WHERE id = 1 AND resume_settlement_run_id = ?""",
                (rs, rowNum) -> rs.getObject("resume_next_at", LocalDateTime.class), settlementRunId));
        return found.stream().filter(Objects::nonNull).findFirst().map(at -> at.toInstant(ZoneOffset.UTC));
    }

    /**
     * 그 회차의 이어 가기 실패를 센다. 저장된 회차가 다르면 처음부터 센다. 지금의 PREPARED 회차가 그 회차가 아니면
     * 아무것도 쓰지 않고 now를 돌려준다. lease가 만료돼 늦게 온 주기가 새 회차의 상태를 덮어쓰지 못하게 한다.
     *
     * @return 다음에 이어 갈 시각
     */
    public Instant recordResumeFailure(long settlementRunId, Instant now, Duration retryMin, Duration retryMax) {
        return tx.execute(status -> {
            // 상태 행을 먼저 잠가, 겹친 주기의 기록이 한 줄로 서게 한다
            int attempts = jdbcTemplate.queryForObject("""
                    SELECT CASE WHEN resume_settlement_run_id = ? THEN resume_attempts ELSE 0 END
                    FROM settlement_schedule_state WHERE id = 1 FOR UPDATE""",
                    Integer.class, settlementRunId) + 1;
            boolean stillPrepared = jdbcTemplate.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM settlement_run WHERE id = ? AND status = 'PREPARED')",
                    Boolean.class, settlementRunId);
            if (!stillPrepared) {
                return now;
            }
            Instant nextAt = now.plus(RetryIntervals.of(attempts, retryMin, retryMax))
                    .truncatedTo(ChronoUnit.MICROS);
            jdbcTemplate.update("""
                    UPDATE settlement_schedule_state
                    SET resume_settlement_run_id = ?, resume_attempts = ?, resume_next_at = ?
                    WHERE id = 1""", settlementRunId, attempts, utc(nextAt));
            return nextAt;
        });
    }

    /** 저장된 회차가 그 회차일 때만 지운다. */
    public void clearResumeFailures(long settlementRunId) {
        tx.executeWithoutResult(status -> jdbcTemplate.update("""
                UPDATE settlement_schedule_state
                SET resume_settlement_run_id = NULL, resume_attempts = 0, resume_next_at = NULL
                WHERE id = 1 AND resume_settlement_run_id = ?""", settlementRunId));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
