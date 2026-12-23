package com.paymentlab.settlement.domain;

/** 운영자가 기다릴 것(AUTO)과 조사할 것(MANUAL)을 가르는 정보. 상태 전이에는 영향이 없다(설계 5.7). */
public enum IssueHandling {
    AUTO,
    MANUAL
}
