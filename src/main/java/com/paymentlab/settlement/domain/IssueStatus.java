package com.paymentlab.settlement.domain;

/** 이슈의 상태(설계 5.7 이슈의 수명). WAITING은 기한 전이라 아직 불일치가 아니다. */
public enum IssueStatus {
    WAITING,
    OPEN,
    RESOLVED
}
