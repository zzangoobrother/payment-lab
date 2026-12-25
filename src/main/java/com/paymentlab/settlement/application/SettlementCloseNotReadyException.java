package com.paymentlab.settlement.application;

import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** 마감의 선행 조건을 채우지 못해 회차를 만들지 않았다(4c 설계 5.3). */
public class SettlementCloseNotReadyException extends RuntimeException {

    private final Set<Unmet> unmet;

    public SettlementCloseNotReadyException(Set<Unmet> unmet) {
        super("마감의 선행 조건을 채우지 못했습니다: " + unmet);
        // 응답에 늘 같은 순서로 싣도록 선언 순서를 유지한다
        EnumSet<Unmet> ordered = EnumSet.noneOf(Unmet.class);
        ordered.addAll(unmet);
        this.unmet = Collections.unmodifiableSet(ordered);
    }

    /** @return 순회 순서는 {@link Unmet}의 선언 순서다 */
    public Set<Unmet> unmet() {
        return unmet;
    }
}
