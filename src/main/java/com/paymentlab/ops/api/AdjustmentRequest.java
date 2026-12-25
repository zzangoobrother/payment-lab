package com.paymentlab.ops.api;

/** 조정 기록 요청 본문. externalAcquisitionId는 생략할 수 있다. 검증은 서비스가 한다. */
public record AdjustmentRequest(String adjustmentRef, String provider, String payoutGroupId,
        String externalAcquisitionId, Long amount, String reason) {
}
