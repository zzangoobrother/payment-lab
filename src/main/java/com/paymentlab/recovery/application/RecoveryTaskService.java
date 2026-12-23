package com.paymentlab.recovery.application;

import com.paymentlab.payment.application.InquiryTaskLease;
import com.paymentlab.payment.application.InquiryTaskState;
import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 결제 흐름의 트랜잭션에 합류해 승인·취소 조회 작업과 보상 취소 전송 작업을 만들고 바꾼다. 호출자가 먼저 Payment -> Leg -> Attempt를 잠가야 한다. */
@Service
public class RecoveryTaskService implements RecoveryScheduling {

    private final RecoveryTaskRepository tasks;

    public RecoveryTaskService(RecoveryTaskRepository tasks) {
        this.tasks = tasks;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void scheduleInquiry(long attemptId, String taskType, Instant nextRunAt, Instant now) {
        RecoveryTask task = switch (taskType) {
            case RecoveryTask.INQUIRE_AUTHORIZATION -> RecoveryTask.inquireAuthorization(attemptId, nextRunAt, now);
            case RecoveryTask.INQUIRE_CANCELLATION -> RecoveryTask.inquireCancellation(attemptId, nextRunAt, now);
            case RecoveryTask.SEND_COMPENSATION_CANCEL ->
                    RecoveryTask.sendCompensationCancel(attemptId, nextRunAt, now);
            default -> throw new IllegalArgumentException("알 수 없는 작업 유형: " + taskType);
        };
        tasks.save(task);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public InquiryTaskState lockInquiry(long attemptId, String taskType) {
        return switch (lockTask(attemptId, taskType).state()) {
            case PENDING -> InquiryTaskState.PENDING;
            case PARKED -> InquiryTaskState.PARKED;
            case DONE -> InquiryTaskState.DONE;
        };
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public InquiryTaskLease lockInquiryLease(long attemptId, String taskType) {
        RecoveryTask task = lockTask(attemptId, taskType);
        InquiryTaskState state = switch (task.state()) {
            case PENDING -> InquiryTaskState.PENDING;
            case PARKED -> InquiryTaskState.PARKED;
            case DONE -> InquiryTaskState.DONE;
        };
        return new InquiryTaskLease(state, task.leaseUntil());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void completeInquiry(long attemptId, String taskType, Instant now) {
        RecoveryTask task = lockTask(attemptId, taskType);
        // 격리된(PARKED) 작업에 늦게 도착한 확정 결과는 같은 트랜잭션에서 작업을 완료한다. 이미 DONE이면 바꾸지 않는다
        switch (task.state()) {
            case PENDING -> task.complete(now);
            case PARKED -> task.completeFromParked(now);
            case DONE -> {
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void scheduleInquiryAfterUnknown(long attemptId, String taskType, Instant nextRunAt, Instant now) {
        RecoveryTask task = lockTask(attemptId, taskType);
        // PARKED는 자동으로 재예약하지 않고(운영자 몫), DONE은 바꿀 것이 없다. Attempt만 UNKNOWN으로 남는다
        if (task.state() == RecoveryTaskState.PENDING) {
            task.scheduleAfterUnknown(nextRunAt, now);
        }
    }

    /** 작업 행을 마지막 순서로 잠근다. 영속성 컨텍스트에 먼저 올리지 않도록 ID만 스칼라로 찾는다. */
    private RecoveryTask lockTask(long attemptId, String taskType) {
        long taskId = tasks.findIdByAttemptIdAndTaskType(attemptId, taskType)
                .orElseThrow(() -> missing(attemptId));
        return tasks.findForUpdateById(taskId).orElseThrow(() -> missing(attemptId));
    }

    private static IllegalStateException missing(long attemptId) {
        return new IllegalStateException("복구 작업이 없습니다: attemptId=" + attemptId);
    }
}
