package com.paymentlab.gateway.port;

/**
 * 외부 결제사 승인 요청 포트.
 */
public interface PaymentGateway {

    /**
     * 승인을 요청한다. 예상 가능한 통신·응답 오류는 {@link GatewayResult.Unknown}으로 반환한다.
     * 설정 오류나 내부 버그 같은 예상 밖 예외는 그대로 전파한다.
     */
    GatewayResult authorize(AuthorizationRequest request);
}
