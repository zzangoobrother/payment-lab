package com.paymentlab.recovery.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 반영 전 공통 검사. 작업 유형마다 달라지는 Payment·Leg 허용 상태만 인자로 받는다. */
final class RecoveryGuard {

    private RecoveryGuard() {
    }

    /**
     * 반영하지 않고 버리는 사유. failure가 있으면 앱 쪽 불변식 위반이라 반영 실패로 세고,
     * 비어 있으면 정상 경합(다른 작업자나 TX2가 먼저 처리)이라 세지 않는다.
     */
    record Discard(String reason, Optional<ApplyFailure> failure) {

        /** 정상 경합. 실패로 세지 않는다. */
        static Discard race(String reason) {
            return new Discard(reason, Optional.empty());
        }

        /** 반영 실패. 사유 문자열은 실패 코드 이름과 같다. */
        static Discard failure(ApplyFailure failure) {
            return new Discard(failure.name(), Optional.of(failure));
        }
    }

    /** 반영하면 안 되는 사유. 반영해도 되면 빈 값. applier 호출 전에 모든 조건을 확인한다. */
    static Optional<Discard> check(ClaimedTask claimed, Payment payment, PaymentLeg leg, PaymentAttempt attempt,
            RecoveryTask task, Set<PaymentStatus> openPayment, Set<LegStatus> openLeg) {
        if (task.state() != RecoveryTaskState.PENDING) {
            return Optional.of(Discard.race("TASK_NOT_PENDING"));
        }
        // taskId와 attemptId는 독립적으로 전달되므로, 잠근 작업이 정말 이 Attempt의 것인지 확인한다
        if (task.attemptId() != attempt.id()) {
            return Optional.of(Discard.failure(ApplyFailure.TASK_ATTEMPT_MISMATCH));
        }
        if (!attempt.provider().equals(claimed.provider())
                || !attempt.merchantRequestId().equals(claimed.merchantRequestId())
                || !attempt.createdAt().equals(claimed.requestedAt())) {
            return Optional.of(Discard.failure(ApplyFailure.REQUEST_MISMATCH));
        }
        if (task.version() != claimed.version()) {
            return Optional.of(Discard.race("VERSION_CHANGED"));
        }
        if (!claimed.owner().equals(task.leaseOwner())) {
            return Optional.of(Discard.race("OWNER_CHANGED"));
        }
        // version·owner가 유지됐는데 작업 유형이나 Attempt operation이 선점 때와 다르면 비정상이다(M-2)
        if (!task.taskType().equals(claimed.taskType()) || !attempt.operation().equals(claimed.operation())) {
            return Optional.of(Discard.failure(ApplyFailure.TASK_OPERATION_MISMATCH));
        }
        if (attempt.status() != AttemptStatus.SENDING && attempt.status() != AttemptStatus.UNKNOWN) {
            return Optional.of(Discard.failure(ApplyFailure.ATTEMPT_RESOLVED));
        }
        if (!leg.paymentId().equals(payment.id()) || attempt.legId() != leg.id()
                || !attempt.id().equals(leg.activeAttemptId())) {
            return Optional.of(Discard.failure(ApplyFailure.MEMBERSHIP_MISMATCH));
        }
        if (!openPayment.contains(payment.status()) || !openLeg.contains(leg.status())) {
            return Optional.of(Discard.failure(ApplyFailure.PAYMENT_OR_LEG_NOT_OPEN));
        }
        return Optional.empty();
    }

    /** 정상 경로에서는 생길 수 없는 식별·요청 불일치. 단건 폐기 로그를 WARN으로 남긴다. */
    private static final Set<ApplyFailure> WARN_FAILURES = Set.of(ApplyFailure.TASK_ATTEMPT_MISMATCH,
            ApplyFailure.REQUEST_MISMATCH, ApplyFailure.TASK_OPERATION_MISMATCH);

    /** 폐기 사유를 남긴다. 식별·요청 불일치는 운영 확인이 필요해 WARN, 그 밖의 폐기는 INFO다. 격리는 기록기가 따로 WARN을 남긴다. */
    static void logDiscard(Logger log, long taskId, long attemptId, Discard discard) {
        if (discard.failure().filter(WARN_FAILURES::contains).isPresent()) {
            log.warn("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}", taskId, attemptId,
                    discard.reason());
        } else {
            log.info("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}", taskId, attemptId,
                    discard.reason());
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
            warnAfterCommit(log, message, paymentId, attemptId);
        }
    }

    /** 커밋이 확정된 뒤에만 WARN을 남긴다. 금액·외부 거래 ID는 넣지 않는다. */
    static void warnAfterCommit(Logger log, String message, long paymentId, long attemptId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("{}: paymentId={}, attemptId={}", message, paymentId, attemptId);
            }
        });
    }
}
