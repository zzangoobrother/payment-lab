package com.paymentlab.gateway.port;

import com.paymentlab.shared.money.Money;

/**
 * 취소 결과 조회의 결과. 응답을 검증하지 못하면 Failed이며 미확정 상태를 유지한다.
 */
public sealed interface CancellationInquiryResult {

    record Canceled(String cancelExtTxId, Money amount) implements CancellationInquiryResult {}

    record Rejected(String rejectCode, Money amount) implements CancellationInquiryResult {}

    /** 기록이 아직 없다(기한 안이면 나중에 생길 수 있다). */
    record NotFound() implements CancellationInquiryResult {}

    /** 기한이 지나 더 이상 처리되지 않는다는 최종 판정. */
    record NotFoundFinal() implements CancellationInquiryResult {}

    record Pending() implements CancellationInquiryResult {}

    /** 같은 요청 ID로 충돌하는 기록이 있다. */
    record Conflict() implements CancellationInquiryResult {}

    record Failed(String reason, InquiryFailure kind) implements CancellationInquiryResult {

        public Failed(String reason) {
            this(reason, InquiryFailure.UNTRUSTED);
        }
    }
}
