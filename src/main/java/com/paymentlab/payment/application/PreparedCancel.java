package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancellationRequest;

/**
 * 취소 TX1 결과. ownedByCaller가 false면 이미 진행·완료된 취소를 가리키며
 * cancelAttemptId·request는 null이다(결제사를 호출하지 않는다).
 */
public record PreparedCancel(long paymentId, boolean ownedByCaller, Long cancelAttemptId,
        CancellationRequest request) {
}
