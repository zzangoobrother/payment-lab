package com.paymentlab.support;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 테스트용 수수료 정책 도우미. 정책 테이블은 테스트마다 비우지 않고, 기반 클래스가 {@link #restoreSeed()}로
 * 시드 정책(버전 1)을 되돌린다.
 */
@TestComponent
public class TestFeePolicies {

    /** V10 마이그레이션이 넣는 시드 정책 버전. */
    public static final String SEED_VERSION = "1";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final TestTime testTime;

    @Autowired
    public TestFeePolicies(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
            TestTime testTime) {
        this.jdbcTemplate = jdbcTemplate;
        this.tx = new TransactionTemplate(transactionManager);
        this.testTime = testTime;
    }

    /** 새 버전과 요율(결제사 → 요율)을 SQL로 직접 넣는다. 아직 재대사하지 않은 상태로 둔다. */
    public void register(String version, LocalDate effectiveFrom, Map<String, String> rates) {
        tx.executeWithoutResult(status -> {
            jdbcTemplate.update("INSERT INTO settlement_policy_version (version, created_at, effective_from,"
                    + " registered_by, reason) VALUES (?, ?, ?, 'test', '테스트')", version, now(), effectiveFrom);
            rates.forEach((provider, rate) -> insertRate(version, provider, rate));
        });
    }

    /** 아직 재대사하지 않은 버전을 모두 재대사한 것으로 표시한다. */
    public void markAllReconciled() {
        jdbcTemplate.update("UPDATE settlement_policy_version SET reconciled_at = ? WHERE reconciled_at IS NULL",
                now());
    }

    /** 시드 외 버전을 지우고 시드의 적용 시작일·재대사 표시·요율을 되돌린다. */
    public void restoreSeed() {
        tx.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM settlement_fee_rule");
            jdbcTemplate.update("DELETE FROM settlement_policy_version WHERE version <> ?", SEED_VERSION);
            jdbcTemplate.update("UPDATE settlement_policy_version SET effective_from = '1970-01-01',"
                    + " reconciled_at = created_at WHERE version = ?", SEED_VERSION);
            insertRate(SEED_VERSION, "A", "0.015000");
            insertRate(SEED_VERSION, "B", "0.015000");
        });
    }

    private void insertRate(String version, String provider, String rate) {
        jdbcTemplate.update("INSERT INTO settlement_fee_rule (version, provider, fee_rate) VALUES (?, ?, ?)",
                version, provider, new BigDecimal(rate));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
    }
}
