package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.domain.FeePolicy;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 지급 그룹 하나를 판정할 수수료 정책을 정한다(4c 설계 5.5 "그룹의 정책"). */
@Component
public class GroupPolicyResolver {

    private final FeePolicyReader feePolicies;

    private final SettlementItemRepository items;

    public GroupPolicyResolver(FeePolicyReader feePolicies, SettlementItemRepository items) {
        this.feePolicies = feePolicies;
        this.items = items;
    }

    /**
     * 확정(CLOSED)한 그룹은 항목에 적힌 버전과 요율이다. 그 뒤에 소급 등록이 있어도 바뀌지 않는다. 아니면 그룹의
     * 매입 영업일에 적용하는 버전이다.
     */
    public FeePolicy policyFor(PayoutGroupKey key, LocalDate acquisitionDate) {
        return items.findClosedGroupItem(key.provider(), key.payoutGroupId())
                .map(item -> new FeePolicy(item.policyVersion(), Map.of(key.provider(), item.feeRate())))
                .orElseGet(() -> feePolicies.applicableOn(acquisitionDate));
    }
}
