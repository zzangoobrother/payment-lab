package com.paymentlab.settlement.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.Optional;

/**
 * 대사 시점의 수수료 정책(설계 5.5). 활성 정책 버전과 그 버전의 결제사별 요율이다.
 *
 * @param version 활성 정책 버전. 활성 버전이 없으면 null
 */
public record FeePolicy(String version, Map<String, BigDecimal> ratesByProvider) {

    public FeePolicy {
        ratesByProvider = Map.copyOf(ratesByProvider);
    }

    public static FeePolicy none() {
        return new FeePolicy(null, Map.of());
    }

    /** 요율이 없으면 비어 있다. 결제사 이름은 대소문자까지 같아야 한다. */
    public Optional<BigDecimal> rateOf(String provider) {
        return Optional.ofNullable(ratesByProvider.get(provider));
    }

    /** 그룹마다 한 번 부른다. 거래별로 절사해 더하지 않는다. 순매입액이 0 이하면 0이다. */
    public static long feeOf(long netPurchase, BigDecimal rate) {
        if (netPurchase <= 0) {
            return 0;
        }
        return BigDecimal.valueOf(netPurchase).multiply(rate).setScale(0, RoundingMode.DOWN).longValueExact();
    }
}
