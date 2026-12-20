package com.paymentlab.gateway.port;

/**
 * 승인 요청 결과. 명시적으로 검증된 APPROVED/DECLINED가 아니면 Unknown이다. 연결 성립 전 실패만 예외적으로 NotSent다.
 */
public sealed interface GatewayResult {

    record Approved(String extTxId) implements GatewayResult {}

    record Declined(String declineCode) implements GatewayResult {}

    /** 요청이 결제사에 전달되지 않았음이 확실하다(연결 성립 전 실패). 응답 timeout 등 일부라도 나갔을 수 있으면 Unknown이다. */
    record NotSent(NotSentReason reason) implements GatewayResult {}

    /** 결과를 확정할 수 없는 상태(타임아웃, 4xx/5xx, 계약 위반 등). 실패로 간주하지 않는다. */
    record Unknown(String reason) implements GatewayResult {}
}
