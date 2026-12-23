package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancellationRequest;

/**
 * 취소 TX1 결과.
 * <ul>
 * <li>ownedByCaller=true, cancelAttemptId≠null: 이 요청이 카드 취소를 시작했다. request가 있고, 응답은 TX2가 반영한 결과를 따른다.</li>
 * <li>ownedByCaller=true, cancelAttemptId=null: 포인트 단독 결제라 이 요청이 TX1에서 취소를 마쳤다. 결제사를 부르지 않는다.</li>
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

    /** 결제사 호출 없이 TX1에서 취소를 마쳤다. */
    static PreparedCancel completedLocally(long paymentId) {
        return new PreparedCancel(paymentId, true, null, null, null, null);
    }

    /** 결제사를 부를 것 없이 이 요청의 취소가 끝났는지. */
    boolean isCompletedLocally() {
        return ownedByCaller && cancelAttemptId == null;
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
