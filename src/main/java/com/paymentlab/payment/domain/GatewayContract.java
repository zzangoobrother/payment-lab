package com.paymentlab.payment.domain;

/** 결제사 연동 계약 버전. LEGACY는 V3 이전 행, WINDOWED는 설계 유효 기한을 지키는 새 시도다. */
public enum GatewayContract {
    LEGACY,
    WINDOWED
}
