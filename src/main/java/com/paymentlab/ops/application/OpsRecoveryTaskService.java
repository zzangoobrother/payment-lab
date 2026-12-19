package com.paymentlab.ops.application;

import com.paymentlab.ops.domain.OpsAuditLog;
import com.paymentlab.ops.infrastructure.AttemptPaymentLookup;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTask.RetryResult;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import jakarta.persistence.criteria.Predicate;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 복구 작업 조회와 운영자 재시도. 재시도는 조회 작업만 예약하며 결제 요청을 다시 보내지 않는다. */
@Service
public class OpsRecoveryTaskService {

    private final RecoveryTaskRepository tasks;
    private final OpsAuditLogRepository auditLogs;
    private final AttemptPaymentLookup paymentLookup;
    private final Clock clock;

    public OpsRecoveryTaskService(RecoveryTaskRepository tasks, OpsAuditLogRepository auditLogs,
            AttemptPaymentLookup paymentLookup, Clock clock) {
        this.tasks = tasks;
        this.auditLogs = auditLogs;
        this.paymentLookup = paymentLookup;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public RecoveryTaskPage list(RecoveryTaskFilter filter, int page, int size) {
        Page<RecoveryTask> result = tasks.findAll(specificationOf(filter),
                PageRequest.of(page, size, Sort.by("nextRunAt", "id")));
        Map<Long, Long> paymentIds = paymentLookup.paymentIdsByAttemptId(
                result.getContent().stream().map(RecoveryTask::attemptId).toList());
        List<RecoveryTaskView> items = result.getContent().stream()
                .map(task -> toView(task, paymentIds.get(task.attemptId())))
                .toList();
        return new RecoveryTaskPage(items, page, size, result.getTotalElements());
    }

    /**
     * 작업 행만 잠그고 재시도한다. 작업이 실제로 바뀐 경우에만 같은 트랜잭션에서 감사 로그 한 행을 쓰므로,
     * 감사 로그 쓰기가 실패하면 작업 변경도 롤백된다. 409·404와 변경 없는 호출은 감사 로그를 남기지 않는다.
     */
    @Transactional
    public RecoveryTaskView retry(long taskId, String operatorId) {
        RecoveryTask task = tasks.findForUpdateById(taskId)
                .orElseThrow(() -> new OpsException(OpsErrorCode.TASK_NOT_FOUND));
        // 시각은 작업 잠금을 얻은 직후에 읽는다. 잠금을 기다리는 동안 lease가 만료됐을 수 있기 때문이다.
        // next_run_at은 DATETIME(6)이라 마이크로초까지만 저장된다. 나노초가 남은 now를 retryNow에 넘기면
        // 같은 시각의 두 번째 호출에서 nextRunAt.equals(now)가 거짓이 되어 변경 없음을 놓치고 감사 로그가 중복된다.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RetryResult result;
        try {
            result = task.retryNow(now);
        } catch (IllegalStateException e) {
            // retryNow는 거부할 때 아무것도 바꾸지 않는다. 상태로 거부 사유를 구분한다
            throw new OpsException(task.state() == RecoveryTaskState.DONE
                    ? OpsErrorCode.TASK_DONE : OpsErrorCode.TASK_IN_PROGRESS);
        }
        if (result.changed()) {
            auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.RETRY_RECOVERY_TASK, OpsAuditLog.RECOVERY_TASK,
                    taskId, result.before().name(), task.state().name(), now));
        }
        Long paymentId = paymentLookup.paymentIdsByAttemptId(List.of(task.attemptId())).get(task.attemptId());
        return toView(task, paymentId);
    }

    private static Specification<RecoveryTask> specificationOf(RecoveryTaskFilter filter) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (filter.states() != null && !filter.states().isEmpty()) {
                predicates.add(root.get("state").in(filter.states()));
            }
            if (filter.taskType() != null) {
                predicates.add(cb.equal(root.get("taskType"), filter.taskType()));
            }
            if (filter.outcome() != null) {
                predicates.add(cb.equal(root.get("lastOutcome"), filter.outcome()));
            }
            if (filter.from() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.<Instant>get("createdAt"), filter.from()));
            }
            if (filter.to() != null) {
                predicates.add(cb.lessThan(root.<Instant>get("createdAt"), filter.to()));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    private static RecoveryTaskView toView(RecoveryTask task, Long paymentId) {
        return new RecoveryTaskView(task.id(), task.taskType(), task.state().name(),
                paymentId == null ? 0L : paymentId, task.attemptId(), task.retryCount(), task.applyFailureCount(),
                task.lastOutcome() == null ? null : task.lastOutcome().name(),
                task.lastFailure() == null ? null : task.lastFailure().name(),
                task.nextRunAt(), task.leaseUntil(), task.alertedAt(), task.parkedAt(), task.createdAt(),
                task.updatedAt());
    }
}
