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
import org.slf4j.Logger;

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

    /** 정상 경로에서는 생길 수 없는 폐기 사유. WARN으로 남긴다. */
    private static final Set<String> INVARIANT_VIOLATIONS = Set.of("TASK_ATTEMPT_MISMATCH", "REQUEST_MISMATCH");

    /** 폐기 사유를 남긴다. 불변식 위반은 운영 확인이 필요해 WARN, 정상 경합은 INFO다. */
    static void logDiscard(Logger log, long taskId, long attemptId, String discardReason) {
        if (INVARIANT_VIOLATIONS.contains(discardReason)) {
            log.warn("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}", taskId, attemptId,
                    discardReason);
        } else {
            log.info("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}", taskId, attemptId,
                    discardReason);
        }
    }
}
