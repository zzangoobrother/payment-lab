package com.paymentlab.settlement.application;

/** 원천 파일을 통째로 거부한 사유. 적재 이력과 응답에 이름을 그대로 쓴다. */
public enum RejectReason {
    /** 크기 상한 초과. 파서가 아니라 크기를 재는 쪽이 던지며 원본을 저장하지 않는다. */
    TOO_LARGE,
    INVALID_ENCODING,
    HEADER_MISMATCH,
    COLUMN_MISMATCH,
    MALFORMED_ROW,
    /** 지급 예정 행의 가맹점이 설정(settlement.merchant-id)과 다르다. */
    MERCHANT_MISMATCH,
    /** 지급 예정 행의 통화가 KRW가 아니다. */
    UNSUPPORTED_CURRENCY,
    ROW_OUT_OF_BUSINESS_DATE,
    TRAILER_MISSING,
    ROW_COUNT_MISMATCH,
    AMOUNT_SUM_MISMATCH
}
