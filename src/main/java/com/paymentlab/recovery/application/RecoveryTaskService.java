package com.paymentlab.recovery.application;

import com.paymentlab.payment.application.RecoveryScheduling;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 결제 흐름의 트랜잭션에 합류해 승인 조회 작업을 만들고 바꾼다. 호출자가 먼저 Payment -> Leg -> Attempt를 잠가야 한다. */
@Service
public class RecoveryTaskService implements RecoveryScheduling {

    private final RecoveryTaskRepository tasks;

    public RecoveryTaskService(RecoveryTaskRepository tasks) {
        this.tasks = tasks;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void scheduleAuthorizationInquiry(long attemptId, Instant nextRunAt, Instant now) {
        tasks.save(RecoveryTask.inquireAuthorization(attemptId, nextRunAt, now));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void completeAuthorizationInquiry(long attemptId, Instant now) {
        lockTask(attemptId).complete(now);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void scheduleAuthorizationInquiryAfterUnknown(long attemptId, Instant nextRunAt, Instant now) {
        lockTask(attemptId).scheduleAfterUnknown(nextRunAt, now);
    }

    /** 작업 행을 마지막 순서로 잠근다. 영속성 컨텍스트에 먼저 올리지 않도록 ID만 스칼라로 찾는다. */
    private RecoveryTask lockTask(long attemptId) {
        long taskId = tasks.findIdByAttemptIdAndTaskType(attemptId, RecoveryTask.INQUIRE_AUTHORIZATION)
                .orElseThrow(() -> missing(attemptId));
        return tasks.findForUpdateById(taskId).orElseThrow(() -> missing(attemptId));
    }

    private static IllegalStateException missing(long attemptId) {
        return new IllegalStateException("복구 작업이 없습니다: attemptId=" + attemptId);
    }
}
