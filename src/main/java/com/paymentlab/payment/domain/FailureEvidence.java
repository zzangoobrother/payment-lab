package com.paymentlab.payment.domain;

/** Payment·Leg를 FAILED로 확정할 수 있는 근거. */
public enum FailureEvidence {
    /** 결제사가 검증을 통과한 거절 응답을 줬다. */
    GATEWAY_DECLINED,
    /** WINDOWED 시도에서 유효 기한이 지난 뒤에도 거래가 없음이 확인됐다(NOT_FOUND_FINAL). */
    CONFIRMED_NOT_PROCESSED,
    /** 가능한 모든 경로가 결제사에 전달되지 못했다(연결 실패·서킷 오픈·벌크헤드 포화). */
    ALL_ROUTES_NOT_SENT
}
