package com.paymentlab.gateway.routing;

import java.util.List;

/**
 * 라우팅 결정. 한 스냅샷에서 얻은 정책 버전과 시도 후보(순서 유지, 열린 회로 제외)를 함께 담는다.
 *
 * @param policyVersion 결정에 쓴 정책 버전
 * @param candidates    시도할 결제사 순서. 비어 있을 수 있다
 */
public record RouteDecision(String policyVersion, List<String> candidates) {

    public RouteDecision {
        candidates = List.copyOf(candidates);
    }
}
