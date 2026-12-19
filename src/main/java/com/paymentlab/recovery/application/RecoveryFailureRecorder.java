package com.paymentlab.recovery.application;

import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 반영 실패 기록기(설계 5.6). 반영 트랜잭션이 롤백되면 그 안에서는 아무것도 남길 수 없으므로,
 * 작업자가 반영이 끝난 뒤 이 별도의 짧은 트랜잭션(REQUIRES_NEW)으로 실패를 기록한다.
 * 작업 행만 잠그고 Attempt·Leg·Payment는 잠그지 않는다. 반영이 계속 실패하는 원인이 그 잠금일 수 있고,
 * 락 순서(Payment -> Leg -> Attempt -> 작업)를 지켜야 하기 때문이다. Attempt의 next_check_at은 바꾸지 않는다.
 * 로그에는 ID와 실패 사유만 남기고 금액·외부 거래 ID는 남기지 않는다.
 */
@Component
public class RecoveryFailureRecorder {

    private static final Logger log = LoggerFactory.getLogger(RecoveryFailureRecorder.class);

    private final RecoveryTaskRepository tasks;
    private final PaymentAttemptRepository attempts;
    private final PaymentLegRepository legs;
    private final RecoveryBackoff backoff;
    private final RecoveryProperties properties;
    private final Clock clock;

    public RecoveryFailureRecorder(RecoveryTaskRepository tasks, PaymentAttemptRepository attempts,
            PaymentLegRepository legs, RecoveryBackoff backoff, RecoveryProperties properties, Clock clock) {
        this.tasks = tasks;
        this.attempts = attempts;
        this.legs = legs;
        this.backoff = backoff;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 선점한 작업의 반영 실패를 기록한다. 작업이 PENDING이 아니거나 version·owner가 선점 때와 다르면
     * 그사이 TX2·다른 작업자·운영 재시도가 처리한 것이므로 아무것도 하지 않는다(완료된 작업을 다시 격리하지 않는다).
     * 상한에 닿으면 PARKED로 격리하고 커밋 뒤 WARN을 한 번 남긴다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void record(ClaimedTask claimed, ApplyFailure failure) {
        RecoveryTask task = tasks.findForUpdateById(claimed.taskId()).orElse(null);
        if (task == null || task.state() != RecoveryTaskState.PENDING || task.version() != claimed.version()
                || !claimed.owner().equals(task.leaseOwner())) {
            return;
        }
        Instant now = clock.instant();
        // 첫 실패는 5초 표의 첫 칸을 쓰도록 증가 전 횟수를 넘긴다(M-3)
        Instant nextRunAt = now.plus(backoff.nextDelay(task.applyFailureCount()));
        boolean parked = task.recordApplyFailure(failure, properties.maxApplyFailures(), nextRunAt, now);
        if (parked) {
            warnAfterCommit(task, claimed, failure);
        }
    }

    /** 커밋이 확정된 뒤에만 남긴다. paymentId는 잠금 없이 읽는다. */
    private void warnAfterCommit(RecoveryTask task, ClaimedTask claimed, ApplyFailure failure) {
        Long paymentId = attempts.findLegIdById(claimed.attemptId())
                .flatMap(legs::findPaymentIdById).orElse(null);
        long taskId = claimed.taskId();
        String taskType = task.taskType();
        long attemptId = claimed.attemptId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("복구 작업을 격리했습니다: taskId={}, taskType={}, paymentId={}, attemptId={}, lastFailure={}",
                        taskId, taskType, paymentId, attemptId, failure);
            }
        });
    }
}
