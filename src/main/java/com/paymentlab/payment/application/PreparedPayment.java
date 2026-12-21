package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;
import java.util.List;

/**
 * TX1 결과. ownedByCaller가 false면 이미 존재하는 결제를 가리키며 attemptId·request·policyVersion은 null이고
 * remainingProviders는 비어 있다. remainingProviders는 TX1이 읽은 후보 중 첫 번째를 뺀 나머지(우회 후보)다.
 */
public record PreparedPayment(long paymentId, boolean ownedByCaller, Long attemptId,
        AuthorizationRequest request, String policyVersion, List<String> remainingProviders) {

    /** 이미 존재하는 결제를 가리키는 재생 결과. */
    static PreparedPayment replayOf(long paymentId) {
        return new PreparedPayment(paymentId, false, null, null, null, List.of());
    }
}
