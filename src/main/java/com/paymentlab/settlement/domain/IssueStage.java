package com.paymentlab.settlement.domain;

/** 이슈가 속한 대사 단계(설계 5.7). INTERNAL은 내부 점검이다. */
public enum IssueStage {
    AUTHORIZATION,
    ACQUISITION,
    DEPOSIT,
    INTERNAL
}
