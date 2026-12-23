package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;
import java.util.List;

/**
 * TX1 결과. ownedByCaller가 false면 이미 존재하는 결제를 가리키며 attemptId·request·policyVersion은 null이고
 * remainingProviders는 비어 있다. remainingProviders는 TX1이 읽은 후보 중 첫 번째를 뺀 나머지(우회 후보)다.
 * 포인트 단독 결제는 TX1에서 끝나 ownedByCaller가 true이면서 같은 필드들이 비어 있다.
 */
public record PreparedPayment(long paymentId, boolean ownedByCaller, Long attemptId,
        AuthorizationRequest request, String policyVersion, List<String> remainingProviders) {

    /** 결제사 호출 없이 TX1에서 끝난 새 결제. */
    static PreparedPayment completedLocally(long paymentId) {
        return new PreparedPayment(paymentId, true, null, null, null, List.of());
    }

    /** 이미 존재하는 결제를 가리키는 재생 결과. */
    static PreparedPayment replayOf(long paymentId) {
        return new PreparedPayment(paymentId, false, null, null, null, List.of());
    }
}
