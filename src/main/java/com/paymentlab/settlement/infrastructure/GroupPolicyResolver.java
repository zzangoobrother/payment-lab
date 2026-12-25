package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.domain.FeePolicy;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/** 지급 그룹 하나를 판정할 수수료 정책을 정한다(4c 설계 5.5 "그룹의 정책"). */
@Component
public class GroupPolicyResolver {

    private final FeePolicyReader feePolicies;

    public GroupPolicyResolver(FeePolicyReader feePolicies) {
        this.feePolicies = feePolicies;
    }

    /** 그룹의 매입 영업일에 적용하는 버전이다. */
    public FeePolicy policyFor(PayoutGroupKey key, LocalDate acquisitionDate) {
        return feePolicies.applicableOn(acquisitionDate);
    }
}
