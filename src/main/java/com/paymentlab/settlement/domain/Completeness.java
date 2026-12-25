package com.paymentlab.settlement.domain;

/** 원천 파일 머리행의 최종본 표시(설계 5.4). FINAL은 그 영업일에 행이 더 생기지 않는다는 결제사의 신호다. */
public enum Completeness {
    FINAL,
    PARTIAL
}
