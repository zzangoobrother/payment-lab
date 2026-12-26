package com.paymentlab.recovery.application;

import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 복구 작업자. 작업을 한 건씩 선점 -> 조회(보상 취소는 전송, 트랜잭션 밖) -> 반영 순서로 처리한다.
 * 여러 건을 한꺼번에 선점하면 앞 작업을 처리하는 동안 뒤 작업의 lease가 만료돼 중복 조회가 생긴다.
 * 이 메서드는 트랜잭션을 열지 않고(NEVER로 상위 트랜잭션 합류도 거부), 선점·반영이 각자 짧은 트랜잭션을 연다. 로그에는 ID·예외 클래스명만 남기고 메시지·금액·외부 값은 남기지 않는다.
 */
@Component
public class RecoveryWorker {

    private static final Logger log = LoggerFactory.getLogger(RecoveryWorker.class);

    private final RecoveryClaimer claimer;
    private final Map<String, RecoveryHandler<?>> handlers;
    private final RecoveryProperties properties;
    private final RecoveryFailureRecorder failureRecorder;
    private final ClaimMetrics claimMetrics;

    public RecoveryWorker(RecoveryClaimer claimer, List<RecoveryHandler<?>> handlers,
            RecoveryProperties properties, RecoveryFailureRecorder failureRecorder, ClaimMetrics claimMetrics) {
        this.claimer = claimer;
        // 같은 작업 유형의 처리기가 둘 이상이면 기동 시점에 IllegalStateException으로 실패한다
        this.handlers = handlers.stream()
                .collect(Collectors.toUnmodifiableMap(RecoveryHandler::taskType, Function.identity()));
        this.properties = properties;
        this.failureRecorder = failureRecorder;
        this.claimMetrics = claimMetrics;
    }

    /**
     * 상위 트랜잭션이 있으면 선점과 반영이 거기에 합류해 선점 잠금을 쥔 채 HTTP를 호출하게 되므로
     * NEVER로 진입을 막는다. 선점·반영은 각자 짧은 트랜잭션을 연다.
     *
     * 한 번의 실행에서 한 작업은 최대 한 번만 선점한다. 선점한 작업 ID를 후보에서 제외해, 재예약 기록기가 실패해
     * lease가 남은 작업이 같은 실행에서 다시 첫 후보가 되어 뒤의 작업을 막는 일이 없게 한다.
     * 반영 실패는 기록기가 백오프로 재예약하므로 max-tasks-per-run이 1이어도 실행 사이의 공정성이 유지된다.
     *
     * @return 이번 실행에서 선점한 작업 수(처리에 실패한 작업 포함)
     */
    @Transactional(propagation = Propagation.NEVER)
    public int runOnce(String owner) {
        int claimedCount = 0;
        // 이번 실행에서 선점한 작업. 반영이 실패해도 같은 실행에서 다시 선점하지 않는다
        Set<Long> claimedTaskIds = new HashSet<>();
        while (claimedCount < properties.maxTasksPerRun()) {
            Optional<ClaimedTask> next;
            try {
                next = claimer.claimNext(owner, Set.copyOf(claimedTaskIds));
            } catch (RuntimeException e) {
                log.error("복구 작업 선점 실패, 이번 실행을 마칩니다: exception={}{}", e.getClass().getSimpleName(),
                        SqlFailureSummary.of(e));
                claimMetrics.failed();
                return claimedCount;
            }
            claimMetrics.succeeded();
            if (next.isEmpty()) {
                break;
            }
            ClaimedTask claimed = next.get();
            claimedCount++;
            claimedTaskIds.add(claimed.taskId());
            // 선점 트랜잭션이 커밋된 뒤(프록시가 반환한 뒤)에 남긴다
            claimed.alert().ifPresent(RecoveryWorker::logAlert);
            process(claimed);
        }
        return claimedCount;
    }

    /**
     * 작업 한 건을 처리한다. 앱 쪽 반영 실패(반영 롤백, 불변식 위반 폐기, 조회 예외, 유형·operation 불일치, 알 수 없는 유형)는
     * 반영 트랜잭션이 끝난 뒤 기록기로 재예약·격리한다(설계 5.6). 결제사 미확정과 정상 경합은 실패가 아니다.
     */
    private void process(ClaimedTask claimed) {
        RecoveryHandler<?> handler = handlers.get(claimed.taskType());
        if (handler == null) {
            // 조회하지 않고 실패로 기록한다(taskType은 DB 값이라 로그에 남겨도 외부 값이 아니다)
            log.error("알 수 없는 복구 작업 유형: taskId={}, attemptId={}, taskType={}",
                    claimed.taskId(), claimed.attemptId(), claimed.taskType());
            recordFailure(claimed, ApplyFailure.UNKNOWN_TASK_TYPE);
            return;
        }
        if (!operationMatches(claimed)) {
            // 엉뚱한 조회로 Mock에 기록이 남지 않도록 외부 조회 전에 막는다
            log.warn("복구 작업 유형과 Attempt operation이 맞지 않아 조회하지 않습니다: taskId={}, attemptId={}, taskType={}",
                    claimed.taskId(), claimed.attemptId(), claimed.taskType());
            recordFailure(claimed, ApplyFailure.TASK_OPERATION_MISMATCH);
            return;
        }
        run(handler, claimed).ifPresent(failure -> recordFailure(claimed, failure));
    }

    /** 허용되는 조합은 승인 조회-AUTHORIZE, 취소 조회·보상 취소 전송-CANCEL뿐이다. */
    private static boolean operationMatches(ClaimedTask claimed) {
        return switch (claimed.taskType()) {
            case RecoveryTask.INQUIRE_AUTHORIZATION -> "AUTHORIZE".equals(claimed.operation());
            case RecoveryTask.INQUIRE_CANCELLATION, RecoveryTask.SEND_COMPENSATION_CANCEL ->
                    "CANCEL".equals(claimed.operation());
            default -> false;
        };
    }

    /**
     * 조회 -> 반영. 조회가 예외를 던지면 INQUIRY_EXCEPTION, 반영 트랜잭션이 롤백되면 APPLY_ROLLBACK이다.
     * 어댑터는 결제사 오류를 Failed 결과로 바꿔 주므로 조회 예외는 앱 쪽 결함이다.
     * 와일드카드 처리기에서 조회·반영이 같은 결과 타입을 공유하도록 타입 변수로 묶는다.
     */
    private static <R> Optional<ApplyFailure> run(RecoveryHandler<R> handler, ClaimedTask claimed) {
        R result;
        try {
            result = handler.inquire(claimed);
        } catch (RuntimeException e) {
            logFailure("복구 조회 실패", claimed, e);
            return Optional.of(ApplyFailure.INQUIRY_EXCEPTION);
        }
        try {
            return handler.apply(claimed, result);
        } catch (RuntimeException e) {
            logFailure("복구 반영 실패", claimed, e);
            return Optional.of(ApplyFailure.APPLY_ROLLBACK);
        }
    }

    private static void logFailure(String message, ClaimedTask claimed, RuntimeException e) {
        log.error("{}: taskId={}, attemptId={}, exception={}{}", message, claimed.taskId(), claimed.attemptId(),
                e.getClass().getSimpleName(), SqlFailureSummary.of(e));
    }

    /** 기록기가 실패하면 로그만 남긴다. 작업은 선점된 채 남고 lease가 만료되면 2a 동작으로 다시 처리된다. */
    private void recordFailure(ClaimedTask claimed, ApplyFailure failure) {
        try {
            failureRecorder.record(claimed, failure);
        } catch (RuntimeException e) {
            log.error("복구 실패 기록 실패: taskId={}, attemptId={}, failure={}, exception={}{}",
                    claimed.taskId(), claimed.attemptId(), failure, e.getClass().getSimpleName(),
                    SqlFailureSummary.of(e));
        }
    }

    private static void logAlert(RecoveryAlert alert) {
        // 유형을 모르면 승인으로 단정하지 않고 중립 문구를 쓴다
        String subject = switch (alert.taskType()) {
            case RecoveryTask.INQUIRE_AUTHORIZATION -> "승인";
            case RecoveryTask.INQUIRE_CANCELLATION -> "취소";
            case RecoveryTask.SEND_COMPENSATION_CANCEL -> "보상 취소";
            default -> "복구 대상";
        };
        log.warn("{} 결과가 장기 미확정입니다: paymentId={}, attemptId={}, retryCount={}, elapsed={}, lastOutcome={}",
                subject, alert.paymentId(), alert.attemptId(), alert.retryCount(), alert.elapsed(),
                alert.lastOutcome() == null ? "NONE" : alert.lastOutcome().name());
    }
}
