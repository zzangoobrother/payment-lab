package com.paymentlab.recovery.application;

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
 * 복구 작업자. 작업을 한 건씩 선점 -> 조회(트랜잭션 밖) -> 반영 순서로 처리한다.
 * 여러 건을 한꺼번에 선점하면 앞 작업을 처리하는 동안 뒤 작업의 lease가 만료돼 중복 조회가 생긴다.
 * 이 메서드는 트랜잭션을 열지 않고(NEVER로 상위 트랜잭션 합류도 거부), 선점·반영이 각자 짧은 트랜잭션을 연다. 로그에는 ID·예외 클래스명만 남기고 메시지·금액·외부 값은 남기지 않는다.
 */
@Component
public class RecoveryWorker {

    private static final Logger log = LoggerFactory.getLogger(RecoveryWorker.class);

    private final RecoveryClaimer claimer;
    private final Map<String, RecoveryHandler<?>> handlers;
    private final RecoveryProperties properties;

    public RecoveryWorker(RecoveryClaimer claimer, List<RecoveryHandler<?>> handlers,
            RecoveryProperties properties) {
        this.claimer = claimer;
        // 같은 작업 유형의 처리기가 둘 이상이면 기동 시점에 IllegalStateException으로 실패한다
        this.handlers = handlers.stream()
                .collect(Collectors.toUnmodifiableMap(RecoveryHandler::taskType, Function.identity()));
        this.properties = properties;
    }

    /**
     * 상위 트랜잭션이 있으면 선점과 반영이 거기에 합류해 선점 잠금을 쥔 채 HTTP를 호출하게 되므로
     * NEVER로 진입을 막는다. 선점·반영은 각자 짧은 트랜잭션을 연다.
     *
     * 한 번의 실행에서 한 작업은 최대 한 번만 선점한다. 반영이 실패하면 재예약되지 않아 lease가 끝난 뒤 같은 작업이 다시
     * 첫 후보가 되므로, 선점한 작업 ID를 후보에서 제외해 뒤의 작업이 막히지 않게 한다.
     * 실행 단위 제외라서 max-tasks-per-run이 1이면 실행 사이의 공정성은 없고, 계속 실패하는 가장 오래된 작업이 다음 실행에서 먼저 재시도된다.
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
                return claimedCount;
            }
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

    private void process(ClaimedTask claimed) {
        RecoveryHandler<?> handler = handlers.get(claimed.taskType());
        if (handler == null) {
            // 처리기가 없는 유형은 작업 행을 건드리지 않고 다음 작업으로 넘어간다
            log.error("알 수 없는 복구 작업 유형: taskId={}, attemptId={}, taskType={}",
                    claimed.taskId(), claimed.attemptId(), claimed.taskType());
            return;
        }
        try {
            run(handler, claimed);
        } catch (RuntimeException e) {
            // 실패한 작업은 선점된 채 남고 lease가 만료되면 다시 처리된다. 다음 작업으로 넘어간다
            log.error("복구 작업 처리 실패: taskId={}, attemptId={}, exception={}{}",
                    claimed.taskId(), claimed.attemptId(), e.getClass().getSimpleName(), SqlFailureSummary.of(e));
        }
    }

    /** 와일드카드 처리기에서 조회·반영이 같은 결과 타입을 공유하도록 타입 변수로 묶는다. */
    private static <R> void run(RecoveryHandler<R> handler, ClaimedTask claimed) {
        R result = handler.inquire(claimed);
        handler.apply(claimed, result);
    }

    private static void logAlert(RecoveryAlert alert) {
        // 유형을 모르면 승인으로 단정하지 않고 중립 문구를 쓴다
        String subject = switch (alert.taskType()) {
            case RecoveryTask.INQUIRE_AUTHORIZATION -> "승인";
            case RecoveryTask.INQUIRE_CANCELLATION -> "취소";
            default -> "복구 대상";
        };
        log.warn("{} 결과가 장기 미확정입니다: paymentId={}, attemptId={}, retryCount={}, elapsed={}, lastOutcome={}",
                subject, alert.paymentId(), alert.attemptId(), alert.retryCount(), alert.elapsed(),
                alert.lastOutcome() == null ? "NONE" : alert.lastOutcome().name());
    }
}
