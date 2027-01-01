package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancellationRequest;

/**
 * 취소 TX1 결과.
 * <ul>
 * <li>ownedByCaller=true, cancelAttemptId≠null: 이 요청이 카드 취소를 시작했다. request가 있고, 응답은 TX2가 반영한 결과를 따른다.</li>
 * <li>ownedByCaller=true, cancelAttemptId=null: 카드 몫이 없어 이 요청이 TX1에서 취소를 마쳤다. 결제사를 부르지 않는다.</li>
 * <li>ownedByCaller=false, lockTimeKind≠null: 새 키가 이미 진행 중이거나 완료된 같은 대상의 취소를 만났다.
 * 부분 취소 뒤에는 결제가 PAID여도 그럴 수 있다.
 * Payment 잠금을 쥔 TX1에서 만든 lockTimeView·lockTimeKind를 그대로 응답한다(설계 §5.3 보장 범위).</li>
 * <li>ownedByCaller=false, lockTimeKind=null: 같은 키 재생. cancelId의 취소 건 상태로 응답한다.</li>
 * </ul>
 * cancelId는 이 요청이 만든 취소 건 또는 재생하는 키가 가리키는 취소 건이다. 가리키는 건이 없으면 null이다.
 */
public record PreparedCancel(long paymentId, boolean ownedByCaller, Long cancelId, Long cancelAttemptId,
        CancellationRequest request, PaymentView lockTimeView, CancelResultKind lockTimeKind) {

    /** 직접 시작한 취소. */
    static PreparedCancel started(long paymentId, long cancelId, long cancelAttemptId, CancellationRequest request) {
        return new PreparedCancel(paymentId, true, cancelId, cancelAttemptId, request, null, null);
    }

    /** 결제사 호출 없이 TX1에서 취소를 마쳤다. */
    static PreparedCancel completedLocally(long paymentId, long cancelId) {
        return new PreparedCancel(paymentId, true, cancelId, null, null, null, null);
    }

    /** 결제사를 부를 것 없이 이 요청의 취소가 끝났는지. */
    boolean isCompletedLocally() {
        return ownedByCaller && cancelAttemptId == null;
    }

    /** 같은 키 재생. 응답은 그 키가 가리키는 취소 건의 상태를 따른다. */
    static PreparedCancel replay(long paymentId, Long cancelId) {
        return new PreparedCancel(paymentId, false, cancelId, null, null, null, null);
    }

    /** 새 키가 잠금 시점에 이미 진행·완료된 취소를 만났다. */
    static PreparedCancel observed(long paymentId, PaymentView view, CancelResultKind kind) {
        return new PreparedCancel(paymentId, false, null, null, null, view, kind);
    }
}
