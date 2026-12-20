package com.paymentlab.gateway.routing;

import com.paymentlab.gateway.adapter.GatewayProperties;
import com.paymentlab.gateway.routing.RoutePolicySnapshot.RuleKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * DB의 활성 라우팅 정책을 읽어 검증한 스냅샷으로 만든다.
 * 활성 버전을 한 번만 읽고 그 버전 값으로 규칙을 조회한다(활성 플래그를 다시 보지 않는다).
 * 예외 메시지에는 버전과 사유만 담는다.
 */
@Component
public class RoutePolicyLoader {

    private static final String WILDCARD = "*";

    private final JdbcTemplate jdbcTemplate;
    private final GatewayProperties gatewayProperties;

    public RoutePolicyLoader(JdbcTemplate jdbcTemplate, GatewayProperties gatewayProperties) {
        this.jdbcTemplate = jdbcTemplate;
        this.gatewayProperties = gatewayProperties;
    }

    /** 활성 정책을 적재한다. 검증에 실패하면 IllegalStateException을 던진다. */
    public RoutePolicySnapshot load() {
        List<String> activeVersions = jdbcTemplate.queryForList(
                "SELECT version FROM route_policy_version WHERE active = TRUE", String.class);
        if (activeVersions.size() != 1) {
            throw new IllegalStateException("활성 라우팅 정책 버전이 정확히 1개여야 합니다 (개수=" + activeVersions.size() + ")");
        }
        String version = activeVersions.get(0);

        Map<RuleKey, List<String>> rules = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT card_group, channel, provider FROM route_policy_rule WHERE version = ? "
                        + "ORDER BY card_group, channel, priority",
                rs -> {
                    RuleKey key = new RuleKey(rs.getString("card_group"), rs.getString("channel"));
                    rules.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("provider"));
                },
                version);

        if (!rules.containsKey(new RuleKey(WILDCARD, WILDCARD))) {
            throw new IllegalStateException("라우팅 정책 " + version + ": 기본 규칙 (*, *)이 없습니다");
        }
        for (List<String> providers : rules.values()) {
            for (String provider : providers) {
                if (!gatewayProperties.providers().containsKey(provider)) {
                    throw new IllegalStateException("라우팅 정책 " + version + ": 설정에 없는 결제사 '" + provider + "'가 규칙에 있습니다");
                }
            }
        }
        return new RoutePolicySnapshot(version, rules);
    }
}
