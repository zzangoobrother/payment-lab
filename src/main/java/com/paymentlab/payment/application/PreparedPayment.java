package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;

/**
 * TX1 결과. ownedByCaller가 false면 이미 존재하는 결제를 가리키며 attemptId·request는 null이다.
 */
public record PreparedPayment(long paymentId, boolean ownedByCaller, Long attemptId,
        AuthorizationRequest request) {
}
