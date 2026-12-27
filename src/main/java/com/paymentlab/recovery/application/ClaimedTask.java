package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.InquiryRequest;
import java.time.Instant;
import java.util.Optional;

/**
 * 선점 결과. version은 선점 트랜잭션이 flush된 뒤의 값(커밋된 행의 version)이고,
 * 반영 단계가 version·owner로 자신의 선점이 아직 유효한지 확인한다.
 * originalExtTxId는 승인 작업에서는 null이다(취소 작업에서만 채워진다).
 * probe는 의심스러운 결제사를 정찰하려고 실행 시각 전에 선점했다는 표시다.
 */
public record ClaimedTask(long taskId, long attemptId, String taskType, String operation, long version,
        String owner, String provider, String merchantRequestId, Instant requestedAt, String originalExtTxId,
        Optional<RecoveryAlert> alert, boolean probe) {

    /** 정찰이 아닌 보통의 선점 결과. */
    public ClaimedTask(long taskId, long attemptId, String taskType, String operation, long version, String owner,
            String provider, String merchantRequestId, Instant requestedAt, String originalExtTxId,
            Optional<RecoveryAlert> alert) {
        this(taskId, attemptId, taskType, operation, version, owner, provider, merchantRequestId, requestedAt,
                originalExtTxId, alert, false);
    }

    /** 승인 조회 요청을 구성한다. */
    public InquiryRequest authorizationInquiry() {
        return new InquiryRequest(provider, merchantRequestId, requestedAt);
    }

    /** 취소 조회 요청을 구성한다. 취소 작업에서만 의미가 있고, 원거래 외부 거래 ID가 없으면 만들 수 없다. */
    public CancellationInquiryRequest cancellationInquiry() {
        if (originalExtTxId == null) {
            throw new IllegalStateException("원거래 외부 거래 ID가 없어 취소 조회를 만들 수 없습니다: taskId=" + taskId);
        }
        return new CancellationInquiryRequest(provider, merchantRequestId, originalExtTxId, requestedAt);
    }
}
