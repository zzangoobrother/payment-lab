package com.paymentlab.recovery.application;

import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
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

    /** 결제사를 가리지 않는 실행의 선점 지표 라벨. */
    static final String ALL_PROVIDERS = "ALL";

    private final RecoveryClaimer claimer;
    private final Map<String, RecoveryHandler<?>> handlers;
    private final RecoveryProperties properties;
    private final RecoveryFailureRecorder failureRecorder;
    private final ClaimMetrics claimMetrics;
    private final Clock clock;

    public RecoveryWorker(RecoveryClaimer claimer, List<RecoveryHandler<?>> handlers,
            RecoveryProperties properties, RecoveryFailureRecorder failureRecorder, ClaimMetrics claimMetrics,
            Clock clock) {
        this.claimer = claimer;
        // 같은 작업 유형의 처리기가 둘 이상이면 기동 시점에 IllegalStateException으로 실패한다
        this.handlers = handlers.stream()
                .collect(Collectors.toUnmodifiableMap(RecoveryHandler::taskType, Function.identity()));
        this.properties = properties;
        this.failureRecorder = failureRecorder;
        this.claimMetrics = claimMetrics;
        this.clock = clock;
    }

    /**
     * 운영 루프는 쓰지 않는다. 테스트가 결제사를 가리지 않고 돌릴 때 쓴다.
     * 결제사를 가리지 않고 실행 시각이 된 작업을 처리한다. 정찰하지 않는다.
     *
     * 상위 트랜잭션이 있으면 선점과 반영이 거기에 합류해 선점 잠금을 쥔 채 HTTP를 호출하게 되므로
     * NEVER로 진입을 막는다. 선점·반영은 각자 짧은 트랜잭션을 연다.
     *
     * @return 이번 실행에서 선점한 작업 수(처리에 실패한 작업 포함)
     */
    @Transactional(propagation = Propagation.NEVER)
    public int runOnce(String owner) {
        return run(ALL_PROVIDERS, excluded -> claimer.claimNext(owner, excluded), null, null).claimed();
    }

    /** claimed는 정찰을 포함해 선점한 수, claimFailed는 선점이 예외로 끝났는지다. */
    public record RunReport(int claimed, boolean claimFailed) {
    }

    /** 한 결제사의 작업만 처리한다. 실행할 작업이 없고 그 결제사가 의심스러우면 한 건만 정찰한다(설계 5.3). */
    @Transactional(propagation = Propagation.NEVER)
    public RunReport runOnce(String owner, String provider, ProviderHealth health) {
        return run(provider, excluded -> claimer.claimNext(owner, provider, excluded),
                () -> claimer.claimProbe(owner, provider), health);
    }

    /**
     * 한 번의 실행에서 한 작업은 최대 한 번만 선점한다. 선점한 작업 ID를 후보에서 제외해, 재예약 기록기가 실패해
     * lease가 남은 작업이 같은 실행에서 다시 첫 후보가 되어 뒤의 작업을 막는 일이 없게 한다.
     * 반영 실패는 기록기가 백오프로 재예약하므로 max-tasks-per-run이 1이어도 실행 사이의 공정성이 유지된다.
     *
     * @param label  선점 지표의 provider 라벨
     * @param probe  정찰용 선점. health가 null이면 쓰지 않는다
     * @param health 결제사의 상태. 결제사를 가리지 않는 실행은 null
     */
    private RunReport run(String label, Function<Set<Long>, Optional<ClaimedTask>> claim,
            Supplier<Optional<ClaimedTask>> probe, ProviderHealth health) {
        int claimedCount = 0;
        // 이번 실행에서 선점한 작업. 반영이 실패해도 같은 실행에서 다시 선점하지 않는다
        Set<Long> claimedTaskIds = new HashSet<>();
        // 종료로 중단된 스레드는 더 선점하지 않는다. 곧바로 실패할 조회가 재시도 횟수를 늘린다
        while (claimedCount < properties.maxTasksPerRun() && !Thread.currentThread().isInterrupted()) {
            Optional<ClaimedTask> next;
            try {
                next = claim.apply(Set.copyOf(claimedTaskIds));
            } catch (RuntimeException e) {
                claimFailed(label, e);
                return new RunReport(claimedCount, true);
            }
            if (next.isEmpty() && claimedCount == 0 && health != null && health.probeDue(clock.instant())) {
                // 정찰 선점까지 끝나야 성공이다. 빈 결과만으로 성공을 세면 정찰 선점의 연속 실패가 지워진다
                return probe(label, probe, health);
            }
            claimMetrics.succeeded(label);
            if (next.isEmpty()) {
                break;
            }
            ClaimedTask claimed = next.get();
            claimedCount++;
            claimedTaskIds.add(claimed.taskId());
            handle(claimed, health);
        }
        return new RunReport(claimedCount, false);
    }

    private RunReport probe(String label, Supplier<Optional<ClaimedTask>> probe, ProviderHealth health) {
        // 첫 선점 뒤에 중단됐으면 정찰도 선점하지 않는다
        if (Thread.currentThread().isInterrupted()) {
            return new RunReport(0, false);
        }
        Optional<ClaimedTask> target;
        try {
            target = probe.get();
        } catch (RuntimeException e) {
            claimFailed(label, e);
            return new RunReport(0, true);
        }
        claimMetrics.succeeded(label);
        target.ifPresent(claimed -> handle(claimed, health));
        return new RunReport(target.isPresent() ? 1 : 0, false);
    }

    private void claimFailed(String label, RuntimeException e) {
        log.error("복구 작업 선점 실패, 이번 실행을 마칩니다: provider={}, exception={}{}", label,
                e.getClass().getSimpleName(), SqlFailureSummary.of(e));
        claimMetrics.failed(label);
    }

    private void handle(ClaimedTask claimed, ProviderHealth health) {
        // 선점 트랜잭션이 커밋된 뒤(프록시가 반환한 뒤)에 남긴다
        claimed.alert().ifPresent(RecoveryWorker::logAlert);
        process(claimed, health);
    }

    /**
     * 작업 한 건을 처리한다. 앱 쪽 반영 실패(반영 롤백, 불변식 위반 폐기, 조회 예외, 유형·operation 불일치, 알 수 없는 유형)는
     * 반영 트랜잭션이 끝난 뒤 기록기로 재예약·격리한다(설계 5.6). 결제사 미확정과 정상 경합은 실패가 아니다.
     */
    private void process(ClaimedTask claimed, ProviderHealth health) {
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
        inquireAndApply(handler, claimed, health).ifPresent(failure -> recordFailure(claimed, failure));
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
    private <R> Optional<ApplyFailure> inquireAndApply(RecoveryHandler<R> handler, ClaimedTask claimed,
            ProviderHealth health) {
        R result;
        try {
            result = handler.inquire(claimed);
        } catch (RuntimeException e) {
            // 결제사를 불렀는지 알 수 없다
            note(health, ProviderSignal.UNCLEAR);
            logFailure("복구 조회 실패", claimed, e);
            return Optional.of(ApplyFailure.INQUIRY_EXCEPTION);
        }
        // 반영이 실패해도 결제사가 답했다는 사실은 남는다
        note(health, handler.signal(result));
        try {
            return handler.apply(claimed, result);
        } catch (RuntimeException e) {
            logFailure("복구 반영 실패", claimed, e);
            return Optional.of(ApplyFailure.APPLY_ROLLBACK);
        }
    }

    private void note(ProviderHealth health, ProviderSignal signal) {
        if (health != null) {
            health.called(signal, clock.instant());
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
