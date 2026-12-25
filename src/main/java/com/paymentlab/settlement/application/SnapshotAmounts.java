package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.domain.AcquisitionKind;
import java.math.BigInteger;
import java.util.List;

/**
 * 그룹 항목에 적을 금액(4c 설계 5.4). 구할 수 없는 값은 null이다. 종류별 합 밖의 값은 4b의
 * {@link DepositRules#amounts}와 같다.
 *
 * @param purchaseSum 순매입액에 들어간 매입의 청구 금액 합
 * @param refundSum 순매입액에 들어간 환불의 청구 금액 합
 */
public record SnapshotAmounts(Long purchaseSum, Long refundSum, Long ourNet, Long ourFee, Long payoutGross,
        Long expectedDeposit) {

    public static SnapshotAmounts of(PayoutGroupFacts facts, List<Member> members) {
        DepositRules.GroupAmounts amounts = DepositRules.amounts(facts);
        return new SnapshotAmounts(sum(members, AcquisitionKind.PURCHASE), sum(members, AcquisitionKind.REFUND),
                amounts.ourNet(), amounts.ourFee(), amounts.payoutGross(), amounts.expectedDeposit());
    }

    /** 항목에 반드시 적어야 하는 합들을 모두 구했으면 true. */
    public boolean complete() {
        return purchaseSum != null && refundSum != null && ourNet != null && payoutGross != null;
    }

    /** 순액이 범위 안이어도 종류별 합은 넘칠 수 있으므로 따로 본다. */
    private static Long sum(List<Member> members, AcquisitionKind kind) {
        BigInteger sum = members.stream()
                .filter(member -> member.counted() && kind.name().equals(member.kind()))
                .map(member -> BigInteger.valueOf(member.requestAmount()))
                .reduce(BigInteger.ZERO, BigInteger::add);
        return sum.bitLength() < Long.SIZE ? sum.longValue() : null;
    }
}
