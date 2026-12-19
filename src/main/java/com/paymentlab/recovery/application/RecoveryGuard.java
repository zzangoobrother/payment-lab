package com.paymentlab.recovery.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import java.util.Set;
import org.slf4j.Logger;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

    /**
     * 미확정 사유에 "진입"할 때만 한 번 경고한다. 직전 결과가 이미 같은 사유인 연속 반복은 경고하지 않고,
     * 다른 결과를 거쳐 다시 들어오면 다시 경고한다. 직전 결과는 재예약이 덮어쓰므로 재예약 전에 판단한다.
     * 로그는 커밋이 확정된 뒤에만 남기며 금액·외부 거래 ID는 넣지 않는다.
     *
     * @param reschedule 작업·Attempt를 재예약하는 동작. 이 함수가 판단 직후 실행한다
     */
    static void rescheduleWarnOnEntry(Logger log, RecoveryTask task, RecoveryOutcome outcome, String message,
            long paymentId, long attemptId, Runnable reschedule) {
        boolean first = task.lastOutcome() != outcome;
        reschedule.run();
        if (first) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.warn("{}: paymentId={}, attemptId={}", message, paymentId, attemptId);
                }
            });
        }
    }
}
