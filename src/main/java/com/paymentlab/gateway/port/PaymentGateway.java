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

    /**
     * 이전 승인 요청의 결과를 조회한다. 예상 가능한 통신·응답 오류는 {@link InquiryResult.Failed}로 반환하고,
     * 설정 오류나 내부 버그는 그대로 전파한다.
     */
    InquiryResult inquire(InquiryRequest request);

    /**
     * 승인된 거래의 취소를 요청한다. 예상 가능한 통신·응답 오류는 {@link CancelResult.Unknown}으로 반환하고,
     * 설정 오류나 내부 버그는 그대로 전파한다.
     */
    CancelResult cancel(CancellationRequest request);

    /**
     * 이전 취소 요청의 결과를 조회한다. 예상 가능한 통신·응답 오류는 {@link CancellationInquiryResult.Failed}로 반환하고,
     * 설정 오류나 내부 버그는 그대로 전파한다.
     */
    CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request);
}
