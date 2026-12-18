package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryRequest;
import java.util.Optional;

/**
 * 선점 결과. version은 선점 트랜잭션이 flush된 뒤의 값(커밋된 행의 version)이고,
 * 반영 단계가 version·owner로 자신의 선점이 아직 유효한지 확인한다.
 */
public record ClaimedTask(long taskId, long attemptId, long version, String owner, InquiryRequest request,
        Optional<RecoveryAlert> alert) {
}
