package com.paymentlab.gateway.routing;

import com.paymentlab.shared.Channel;
import org.springframework.stereotype.Component;

/** 카드 유형·채널로 시도할 결제사 후보를 정한다. 정책 스냅샷은 호출당 한 번만 읽는다. */
@Component
public class Router {

    private final RoutePolicyCache policies;
    private final ProviderCircuits circuits;

    public Router(RoutePolicyCache policies, ProviderCircuits circuits) {
        this.policies = policies;
        this.circuits = circuits;
    }

    /** 정책 순서를 유지하되 회로가 열린 결제사는 뺀다. 후보가 없으면 빈 목록을 담아 돌려준다. */
    public RouteDecision route(String cardGroup, Channel channel) {
        RoutePolicySnapshot snapshot = policies.current();
        var candidates = snapshot.providersFor(cardGroup, channel).stream()
                .filter(provider -> !circuits.isOpen(provider))
                .toList();
        return new RouteDecision(snapshot.version(), candidates);
    }
}
