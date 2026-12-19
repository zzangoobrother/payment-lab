package com.paymentlab.recovery.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import java.util.Set;

/** 반영 전 공통 검사. 작업 유형마다 달라지는 Payment·Leg 허용 상태만 인자로 받는다. */
final class RecoveryGuard {

    private RecoveryGuard() {
    }

    /** 반영하면 안 되는 사유. 반영해도 되면 null. applier 호출 전에 모든 조건을 확인한다. */
    static String discardReason(ClaimedTask claimed, Payment payment, PaymentLeg leg, PaymentAttempt attempt,
            RecoveryTask task, Set<PaymentStatus> openPayment, Set<LegStatus> openLeg) {
        if (task.state() != RecoveryTaskState.PENDING) {
            return "TASK_NOT_PENDING";
        }
        // taskId와 attemptId는 독립적으로 전달되므로, 잠근 작업이 정말 이 Attempt의 것인지 확인한다
        if (task.attemptId() != attempt.id()) {
            return "TASK_ATTEMPT_MISMATCH";
        }
        if (!attempt.provider().equals(claimed.provider())
                || !attempt.merchantRequestId().equals(claimed.merchantRequestId())
                || !attempt.createdAt().equals(claimed.requestedAt())) {
            return "REQUEST_MISMATCH";
        }
        if (task.version() != claimed.version()) {
            return "VERSION_CHANGED";
        }
        if (!claimed.owner().equals(task.leaseOwner())) {
            return "OWNER_CHANGED";
        }
        if (attempt.status() != AttemptStatus.SENDING && attempt.status() != AttemptStatus.UNKNOWN) {
            return "ATTEMPT_RESOLVED";
        }
        if (!leg.paymentId().equals(payment.id()) || attempt.legId() != leg.id()
                || !attempt.id().equals(leg.activeAttemptId())) {
            return "MEMBERSHIP_MISMATCH";
        }
        if (!openPayment.contains(payment.status()) || !openLeg.contains(leg.status())) {
            return "PAYMENT_OR_LEG_NOT_OPEN";
        }
        return null;
    }
}
