package com.paymentlab.settlement.application;

import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import java.util.Set;

/** 마감의 선행 조건을 채우지 못해 회차를 만들지 않았다(4c 설계 5.3). */
public class SettlementCloseNotReadyException extends RuntimeException {

    private final Set<Unmet> unmet;

    public SettlementCloseNotReadyException(Set<Unmet> unmet) {
        super("마감의 선행 조건을 채우지 못했습니다: " + unmet);
        this.unmet = Set.copyOf(unmet);
    }

    public Set<Unmet> unmet() {
        return unmet;
    }
}
