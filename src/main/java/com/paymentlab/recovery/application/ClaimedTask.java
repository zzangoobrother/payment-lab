package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryRequest;
import java.time.Instant;
import java.util.Optional;

/**
 * 선점 결과. version은 선점 트랜잭션이 flush된 뒤의 값(커밋된 행의 version)이고,
 * 반영 단계가 version·owner로 자신의 선점이 아직 유효한지 확인한다.
 * originalExtTxId는 승인 작업에서는 null이다(취소 작업에서만 채워진다).
 */
public record ClaimedTask(long taskId, long attemptId, String taskType, String operation, long version,
        String owner, String provider, String merchantRequestId, Instant requestedAt, String originalExtTxId,
        Optional<RecoveryAlert> alert) {

    /** 승인 조회 요청을 구성한다. */
    public InquiryRequest authorizationInquiry() {
        return new InquiryRequest(provider, merchantRequestId, requestedAt);
    }
}
