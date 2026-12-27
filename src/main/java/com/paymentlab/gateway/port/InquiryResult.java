package com.paymentlab.gateway.port;

import com.paymentlab.shared.money.Money;

/**
 * 승인 결과 조회 응답. 검증을 통과한 응답만 Approved/Declined/NotFound/NotFoundFinal/Pending이며,
 * 통신 오류나 계약 위반은 Failed(조회 실패, 미확정 유지)다.
 */
public sealed interface InquiryResult {

    record Approved(String extTxId, Money amount) implements InquiryResult {}

    record Declined(String declineCode, Money amount) implements InquiryResult {}

    /** 결제사가 아직 해당 요청을 찾지 못함(나중에 도착할 수 있음). */
    record NotFound() implements InquiryResult {}

    /** 결제사가 해당 요청이 영구히 존재하지 않음을 확정함. */
    record NotFoundFinal() implements InquiryResult {}

    /** 결제사가 처리 중이라고 응답함. */
    record Pending() implements InquiryResult {}

    /** 조회 자체가 실패했거나 응답을 신뢰할 수 없음. */
    record Failed(String reason, InquiryFailure kind) implements InquiryResult {

        public Failed(String reason) {
            this(reason, InquiryFailure.UNTRUSTED);
        }
    }
}
