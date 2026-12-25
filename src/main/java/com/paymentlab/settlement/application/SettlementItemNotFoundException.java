package com.paymentlab.settlement.application;

/** 확정한 그룹 항목이 없거나, 그 항목에 그 구성 거래가 없다. */
public class SettlementItemNotFoundException extends RuntimeException {

    public SettlementItemNotFoundException(String provider, String payoutGroupId) {
        super("확정한 항목이 없습니다: provider=" + provider + ", payoutGroupId=" + payoutGroupId);
    }
}
