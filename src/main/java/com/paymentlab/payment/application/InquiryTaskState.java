package com.paymentlab.payment.application;

/** TX2가 잠근 조회 작업의 상태. recovery의 작업 상태를 payment가 모르는 채로 분기할 수 있게 하는 값이다. */
public enum InquiryTaskState {
    /** 복구 대상. 기존 확정·미확정 규칙을 따른다. */
    PENDING,
    /** 격리됨. 확정이면 작업을 완료하고, 미확정이면 작업을 바꾸지 않는다. */
    PARKED,
    /** 이미 완료됨. 아무것도 바꾸지 않는다. */
    DONE
}
