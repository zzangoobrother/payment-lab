package com.paymentlab.gateway.routing;

import com.paymentlab.shared.Channel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 한 버전의 라우팅 정책을 담은 불변 스냅샷. 정책 교체는 스냅샷 참조를 통째로 바꾸는 방식으로만 한다.
 *
 * @param version 정책 버전
 * @param rules   (카드 그룹, 채널) 규칙별 결제사 목록. priority 오름차순으로 정렬돼 있어야 한다
 */
public record RoutePolicySnapshot(String version, Map<RuleKey, List<String>> rules) {

    /** 규칙 키. '*'는 모든 값을 뜻한다. */
    public record RuleKey(String cardGroup, String channel) {}

    private static final String WILDCARD = "*";

    public RoutePolicySnapshot {
        Map<RuleKey, List<String>> copy = new HashMap<>();
        rules.forEach((key, providers) -> copy.put(key, List.copyOf(providers)));
        rules = Map.copyOf(copy);
    }

    /**
     * 시도할 결제사 순서를 돌려준다. (카드 그룹, 채널) → (카드 그룹, *) → (*, 채널) → (*, *) 순으로
     * 처음 일치하는 규칙을 쓴다. 일치하는 규칙이 없으면 빈 목록이다.
     */
    public List<String> providersFor(String cardGroup, Channel channel) {
        String channelName = channel.name();
        RuleKey[] candidates = {
                new RuleKey(cardGroup, channelName),
                new RuleKey(cardGroup, WILDCARD),
                new RuleKey(WILDCARD, channelName),
                new RuleKey(WILDCARD, WILDCARD)
        };
        for (RuleKey candidate : candidates) {
            List<String> providers = rules.get(candidate);
            if (providers != null) {
                return providers;
            }
        }
        return List.of();
    }
}
