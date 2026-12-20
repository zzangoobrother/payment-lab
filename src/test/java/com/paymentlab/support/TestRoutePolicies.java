package com.paymentlab.support;

import com.paymentlab.gateway.routing.RoutePolicyCache;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 테스트용 라우팅 정책 도우미. 정책 테이블은 테스트마다 비우지 않으므로,
 * 정책을 바꾼 테스트는 반드시 {@link #restoreSeed()}로 시드 정책(2026-12-20.1)을 되돌려야 한다.
 */
@TestComponent
public class TestRoutePolicies {

    /** V5 마이그레이션이 넣는 시드 정책 버전. */
    public static final String SEED_VERSION = "2026-12-20.1";

    /** 한 (카드 그룹, 채널) 규칙. providers는 priority 순서다. */
    public record Rule(String cardGroup, String channel, List<String> providers) {

        public static Rule of(String cardGroup, String channel, String... providers) {
            return new Rule(cardGroup, channel, List.of(providers));
        }
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final RoutePolicyCache cache;
    private final TestTime testTime;

    @Autowired
    public TestRoutePolicies(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
            RoutePolicyCache cache, TestTime testTime) {
        this.jdbcTemplate = jdbcTemplate;
        this.tx = new TransactionTemplate(transactionManager);
        this.cache = cache;
        this.testTime = testTime;
    }

    /** 새 버전을 한 트랜잭션에서 만들어 활성화하고 캐시를 다시 적재한다. 기존 활성 버전은 비활성이 된다. */
    public void activate(String version, List<Rule> rules) {
        tx.executeWithoutResult(status -> {
            jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE active = TRUE");
            jdbcTemplate.update("INSERT INTO route_policy_version (version, active, created_at) VALUES (?, TRUE, ?)",
                    version, LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC));
            for (Rule rule : rules) {
                int priority = 1;
                for (String provider : rule.providers()) {
                    jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, "
                            + "priority) VALUES (?, ?, ?, ?, ?)", version, rule.cardGroup(), rule.channel(),
                            provider, priority++);
                }
            }
        });
        cache.reload();
    }

    /** 시드 외 버전을 지우고 시드를 활성으로 되돌린 뒤 캐시를 다시 적재한다. */
    public void restoreSeed() {
        // 이미 시드만 남아 활성이면 쓰지 않는다
        Integer notSeed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM route_policy_version WHERE version <> ?", Integer.class, SEED_VERSION);
        Integer seedActive = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM route_policy_version WHERE version = ? AND active = TRUE", Integer.class,
                SEED_VERSION);
        if (notSeed == 0 && seedActive == 1 && cache.current().version().equals(SEED_VERSION)) {
            return;
        }
        tx.executeWithoutResult(status -> {
            jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE active = TRUE");
            jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version <> ?", SEED_VERSION);
            jdbcTemplate.update("DELETE FROM route_policy_version WHERE version <> ?", SEED_VERSION);
            jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", SEED_VERSION);
        });
        cache.reload();
    }
}
