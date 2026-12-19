package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancellationRequest;

/**
 * 취소 TX1 결과.
 * <ul>
 * <li>ownedByCaller=true: 이 요청이 취소를 시작했다. cancelAttemptId·request가 있고, 응답은 TX2가 반영한 결과를 따른다.</li>
 * <li>ownedByCaller=false, lockTimeKind≠null: 새 키가 이미 CANCELING·CANCELED인 결제를 만났다.
 * Payment 잠금을 쥔 TX1에서 만든 lockTimeView·lockTimeKind를 그대로 응답한다(설계 §5.3 보장 범위).</li>
 * <li>ownedByCaller=false, lockTimeKind=null: 같은 키 재생. 현재 상태로 응답한다.</li>
 * </ul>
 */
public record PreparedCancel(long paymentId, boolean ownedByCaller, Long cancelAttemptId,
        CancellationRequest request, PaymentView lockTimeView, CancelResultKind lockTimeKind) {

    /** 직접 시작한 취소. */
    static PreparedCancel started(long paymentId, long cancelAttemptId, CancellationRequest request) {
        return new PreparedCancel(paymentId, true, cancelAttemptId, request, null, null);
    }

    /** 같은 키 재생. 응답은 현재 상태를 따른다. */
    static PreparedCancel replay(long paymentId) {
        return new PreparedCancel(paymentId, false, null, null, null, null);
    }

    /** 새 키가 잠금 시점에 이미 진행·완료된 취소를 만났다. */
    static PreparedCancel observed(long paymentId, PaymentView view, CancelResultKind kind) {
        return new PreparedCancel(paymentId, false, null, null, view, kind);
    }
}
