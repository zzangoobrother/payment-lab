package com.paymentlab.settlement.domain;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 이슈의 상태(설계 5.7 이슈의 수명, 4c 설계 5.6). WAITING은 기한 전이라 아직 불일치가 아니고,
 * CLOSED는 사람이 수동으로 종결한 것이다.
 */
public enum IssueStatus {
    WAITING,
    OPEN,
    RESOLVED,
    CLOSED;

    private static final Set<IssueStatus> UNRESOLVED = Collections.unmodifiableSet(EnumSet.of(WAITING, OPEN));

    /** 아직 처리할 일이 남았으면 true. RESOLVED와 CLOSED는 아니다. */
    public boolean isUnresolved() {
        return UNRESOLVED.contains(this);
    }

    public static Set<IssueStatus> unresolved() {
        return UNRESOLVED;
    }
}
