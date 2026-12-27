package com.paymentlab.recovery.application;

/** 조회나 전송 한 번이 결제사의 상태에 대해 알려 주는 것(설계 5.2의 표). */
public enum ProviderSignal {
    ANSWERED,
    NO_RESPONSE,
    /** 불렀지만 상태를 말해 주지 않는다. 호출 시각만 남긴다. */
    UNCLEAR,
    /** 결제사를 부르지 않았다. 호출 시각도 남기지 않는다. */
    NOT_CALLED
}
