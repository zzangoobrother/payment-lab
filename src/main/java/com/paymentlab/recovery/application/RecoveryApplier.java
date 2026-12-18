package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.GatewayContract;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 조회 결과 반영(짧은 TX). Payment -> Leg -> Attempt -> 작업 순서로 잠근 뒤, 선점이 아직 유효하고 상태가 맞을 때만
 * 설계 5.4의 결과 표대로 반영한다. 하나라도 다르면 아무것도 쓰지 않고 돌아간다.
 * AttemptResultApplier가 던지는 예외는 호출 트랜잭션을 rollback-only로 만들므로, 모든 검사를 호출 전에 끝낸다.
 * 이 클래스는 TX2 전용 RecoveryTaskService를 쓰지 않는다. 그 경로는 version·lease_owner를 검사하지 않는다.
 */
@Component
public class RecoveryApplier {

    private static final Logger log = LoggerFactory.getLogger(RecoveryApplier.class);

    /** 정상 경로에서는 생길 수 없는 폐기 사유. WARN으로 남긴다. */
    private static final Set<String> INVARIANT_VIOLATIONS = Set.of("TASK_ATTEMPT_MISMATCH", "REQUEST_MISMATCH");

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final RecoveryTaskRepository tasks;
    private final AttemptResultApplier applier;
    private final RecoveryBackoff backoff;
    private final Clock clock;

    public RecoveryApplier(PaymentRepository payments, PaymentLegRepository legs, PaymentAttemptRepository attempts,
            RecoveryTaskRepository tasks, AttemptResultApplier applier, RecoveryBackoff backoff, Clock clock) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.tasks = tasks;
        this.applier = applier;
        this.backoff = backoff;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void apply(ClaimedTask claimed, InquiryResult result) {
        long attemptId = claimed.attemptId();
        // 엔티티를 영속성 컨텍스트에 올리지 않도록 상위 ID만 스칼라로 조회한다
        long legId = attempts.findLegIdById(attemptId)
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + attemptId));
        long paymentId = legs.findPaymentIdById(legId)
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + legId));

        Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
        PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
        PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();
        RecoveryTask task = tasks.findForUpdateById(claimed.taskId()).orElseThrow();

        String discardReason = discardReason(claimed, payment, leg, attempt, task);
        if (discardReason != null) {
            if (INVARIANT_VIOLATIONS.contains(discardReason)) {
                // 정상 경로에서는 생길 수 없는 작업·Attempt·요청 불일치라 운영 확인이 필요하다
                log.warn("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}",
                        claimed.taskId(), attemptId, discardReason);
            } else {
                log.info("복구 결과를 반영하지 않고 버립니다: taskId={}, attemptId={}, reason={}",
                        claimed.taskId(), attemptId, discardReason);
            }
            return;
        }

        Instant now = clock.instant();
        switch (result) {
            case InquiryResult.Approved approved -> {
                if (!approved.amount().equals(attempt.amount())) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return;
                }
                applier.approve(payment, leg, attempt, approved.extTxId(), now);
                task.complete(now);
            }
            case InquiryResult.Declined declined -> {
                if (!declined.amount().equals(attempt.amount())) {
                    amountMismatch(payment, leg, attempt, task, now);
                    return;
                }
                applier.decline(payment, leg, attempt, now);
                task.complete(now);
            }
            case InquiryResult.NotFoundFinal ignored -> {
                if (attempt.gatewayContract() != GatewayContract.WINDOWED) {
                    // 유효 기한을 보장하지 못하는 계약에서는 확정 미처리로 보지 않는다
                    reschedule(RecoveryOutcome.LEGACY_NOT_FOUND_FINAL, payment, leg, attempt, task, now);
                    return;
                }
                applier.notSent(payment, leg, attempt, now);
                task.complete(now);
            }
            case InquiryResult.NotFound ignored ->
                    reschedule(RecoveryOutcome.NOT_FOUND, payment, leg, attempt, task, now);
            case InquiryResult.Pending ignored ->
                    reschedule(RecoveryOutcome.PENDING, payment, leg, attempt, task, now);
            case InquiryResult.Failed ignored ->
                    reschedule(RecoveryOutcome.INQUIRY_FAILED, payment, leg, attempt, task, now);
        }
    }

    /** 반영하면 안 되는 사유. 반영해도 되면 null. applier 호출 전에 모든 조건을 확인한다. */
    private static String discardReason(ClaimedTask claimed, Payment payment, PaymentLeg leg,
            PaymentAttempt attempt, RecoveryTask task) {
        if (task.state() != RecoveryTaskState.PENDING) {
            return "TASK_NOT_PENDING";
        }
        // taskId와 attemptId는 독립적으로 전달되므로, 잠근 작업이 정말 이 Attempt의 것인지 확인한다
        if (task.attemptId() != attempt.id()) {
            return "TASK_ATTEMPT_MISMATCH";
        }
        InquiryRequest request = claimed.request();
        if (!attempt.provider().equals(request.provider())
                || !attempt.merchantRequestId().equals(request.merchantRequestId())
                || !attempt.createdAt().equals(request.requestedAt())) {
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
        if ((payment.status() != PaymentStatus.PROCESSING && payment.status() != PaymentStatus.UNKNOWN)
                || (leg.status() != LegStatus.PROCESSING && leg.status() != LegStatus.UNKNOWN)) {
            return "PAYMENT_OR_LEG_NOT_OPEN";
        }
        return null;
    }

    private void amountMismatch(Payment payment, PaymentLeg leg, PaymentAttempt attempt, RecoveryTask task,
            Instant now) {
        // 정책: 불일치 상태에 들어올 때마다 한 번 경고한다. 직전 결과가 이미 AMOUNT_MISMATCH인 연속 불일치는
        // 경고하지 않고, 다른 결과(예: INQUIRY_FAILED)를 거쳐 다시 불일치가 되면 다시 경고한다.
        boolean first = task.lastOutcome() != RecoveryOutcome.AMOUNT_MISMATCH;
        reschedule(RecoveryOutcome.AMOUNT_MISMATCH, payment, leg, attempt, task, now);
        if (first) {
            long paymentId = payment.id();
            long attemptId = attempt.id();
            // 커밋이 확정된 뒤에만 남긴다. 금액·외부 거래 ID는 로그에 넣지 않는다
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.warn("조회 금액 불일치로 미확정을 유지합니다: paymentId={}, attemptId={}", paymentId, attemptId);
                }
            });
        }
    }

    /** Attempt의 next_check_at과 작업의 next_run_at이 같은 값이 되도록 한 번 계산한 시각을 둘 다에 쓴다. */
    private void reschedule(RecoveryOutcome outcome, Payment payment, PaymentLeg leg, PaymentAttempt attempt,
            RecoveryTask task, Instant now) {
        Instant next = now.plus(backoff.nextDelay(task.retryCount() + 1));
        applier.unresolved(payment, leg, attempt, next, now);
        task.reschedule(outcome, next, now);
    }
}
