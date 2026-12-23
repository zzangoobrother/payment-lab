package com.paymentlab.gateway.routing;

import com.paymentlab.gateway.adapter.GatewayProperties;
import com.paymentlab.gateway.routing.RoutePolicySnapshot.RuleKey;
import com.paymentlab.shared.CardGroups;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.RoutePolicyVersions;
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

    /**
     * 정책 검증 실패. 메시지는 고정 사유와 (형식이 유효한) 버전만 담으므로 그대로 로그에 남겨도 안전하다.
     */
    public static class PolicyValidationException extends IllegalStateException {
        PolicyValidationException(String message) {
            super(message);
        }
    }

    /** 활성 정책을 적재한다. 검증에 실패하면 PolicyValidationException을 던진다. */
    public RoutePolicySnapshot load() {
        List<String> activeVersions = jdbcTemplate.queryForList(
                "SELECT version FROM route_policy_version WHERE active = TRUE", String.class);
        if (activeVersions.size() != 1) {
            throw new PolicyValidationException("활성 라우팅 정책 버전이 정확히 1개여야 합니다 (개수=" + activeVersions.size() + ")");
        }
        String version = activeVersions.get(0);
        if (!RoutePolicyVersions.isValid(version)) {
            // 형식이 잘못된 버전 값은 메시지에 담지 않는다
            throw new PolicyValidationException("활성 라우팅 정책 버전의 형식이 올바르지 않습니다");
        }

        Map<RuleKey, List<String>> rules = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT card_group, channel, provider FROM route_policy_rule WHERE version = ? "
                        + "ORDER BY card_group, channel, priority",
                rs -> {
                    RuleKey key = new RuleKey(rs.getString("card_group"), rs.getString("channel"));
                    rules.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("provider"));
                },
                version);

        for (RuleKey key : rules.keySet()) {
            // 잘못된 키는 조회 키(Channel.name(), 대문자 카드 그룹)와 영원히 일치하지 않아 규칙이 조용히 무시된다.
            // 입력 원문은 메시지에 담지 않는다
            if (!isValidChannel(key.channel())) {
                throw new PolicyValidationException("라우팅 정책 " + version + ": 규칙의 채널이 '*' 또는 채널 이름이 아닙니다");
            }
            if (!WILDCARD.equals(key.cardGroup()) && !CardGroups.isValid(key.cardGroup())) {
                throw new PolicyValidationException("라우팅 정책 " + version + ": 규칙의 카드 그룹 형식이 올바르지 않습니다");
            }
        }
        if (!rules.containsKey(new RuleKey(WILDCARD, WILDCARD))) {
            throw new PolicyValidationException("라우팅 정책 " + version + ": 기본 규칙 (*, *)이 없습니다");
        }
        for (List<String> providers : rules.values()) {
            for (String provider : providers) {
                if (GatewayProperties.isReservedProviderName(provider)) {
                    throw new PolicyValidationException("라우팅 정책 " + version + ": 예약된 결제사 이름입니다");
                }
                if (!gatewayProperties.providers().containsKey(provider)) {
                    throw new PolicyValidationException("라우팅 정책 " + version + ": 활성 정책에 설정되지 않은 결제사가 있습니다");
                }
            }
        }
        return new RoutePolicySnapshot(version, rules);
    }

    private static boolean isValidChannel(String channel) {
        if (WILDCARD.equals(channel)) {
            return true;
        }
        for (Channel candidate : Channel.values()) {
            if (candidate.name().equals(channel)) {
                return true;
            }
        }
        return false;
    }
}
