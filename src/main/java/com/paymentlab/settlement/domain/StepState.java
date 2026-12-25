package com.paymentlab.settlement.domain;

/** 지금의 사실로 본 단계의 상태(4d 설계 5.3). 저장하지 않는다. */
public enum StepState {
    /** 끝났다 */
    DONE,
    /** 실행할 것이다 */
    RUN,
    /** 앞선 일을 기다린다 */
    WAITING,
    /** 기한이 지나 넘어갔다. ①에만 있다 */
    WAIVED,
    /** 다시 실행해도 끝나지 않아 운영자가 필요하다 */
    BLOCKED
}
