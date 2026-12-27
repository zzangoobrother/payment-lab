package com.paymentlab.recovery.application;

import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository.PullTarget;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결제사가 살아나면 응답 없음으로 밀린 조회를 앞당긴다(설계 5.4). 작업 행만 한 건씩 잠근다.
 * IN 목록으로 잠그면 작은 테이블에서 요청하지 않은 행까지 잠길 수 있다.
 * 묶음마다 트랜잭션을 따로 열어야 하므로 {@code @Transactional}의 자기 호출 대신 TransactionTemplate을 쓴다.
 */
@Component
public class RecoveryPuller {

    private static final Logger log = LoggerFactory.getLogger(RecoveryPuller.class);

    /** 한 트랜잭션에서 당기는 작업 수. */
    private static final int BATCH_SIZE = 100;

    private final RecoveryTaskRepository tasks;
    private final TransactionTemplate batchTx;
    private final Clock clock;

    public RecoveryPuller(RecoveryTaskRepository tasks, PlatformTransactionManager transactionManager, Clock clock) {
        this.tasks = tasks;
        this.batchTx = new TransactionTemplate(transactionManager);
        this.batchTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    /** pulled는 커밋된 것만 센다. */
    public record PullResult(int pulled, boolean newerFailure, boolean failed) {
    }

    /**
     * aliveAt보다 먼저 실패한 작업을 당긴다. 묶음 하나가 실패하면 로그를 남기고 거기서 멈추며, 예외를 던지지 않는다.
     * newerFailure는 aliveAt과 같거나 나중에 실패한 대상이 남아 있는지, failed는 도중에 멈췄는지다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public PullResult pull(String provider, Instant aliveAt) {
        int pulled = 0;
        boolean newerFailure = false;
        boolean failed = false;
        try {
            List<PullTarget> targets = tasks.findPullTargets(provider, clock.instant());
            newerFailure = targets.stream().anyMatch(target -> !target.updatedAt().isBefore(aliveAt));
            List<Long> ids = targets.stream()
                    .filter(target -> target.updatedAt().isBefore(aliveAt))
                    .map(PullTarget::id)
                    .toList();
            for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
                // 종료로 중단됐으면 남은 묶음을 시작하지 않는다. 장애가 아니므로 ERROR는 남기지 않는다
                if (Thread.currentThread().isInterrupted()) {
                    failed = true;
                    break;
                }
                List<Long> batch = ids.subList(from, Math.min(from + BATCH_SIZE, ids.size()));
                pulled += batchTx.execute(status -> pullBatch(batch, aliveAt));
            }
        } catch (RuntimeException e) {
            failed = true;
            log.error("밀린 복구 조회를 앞당기지 못했습니다: provider={}, exception={}", provider,
                    e.getClass().getSimpleName());
        }
        if (pulled > 0) {
            log.info("밀린 복구 조회를 앞당겼습니다: provider={}, count={}", provider, pulled);
        }
        return new PullResult(pulled, newerFailure, failed);
    }

    private int pullBatch(List<Long> ids, Instant aliveAt) {
        Instant now = clock.instant();
        int pulled = 0;
        for (long id : ids) {
            var locked = tasks.lockPullTarget(id, now, aliveAt);
            if (locked.isPresent()) {
                locked.get().bringForward(aliveAt, now);
                pulled++;
            }
        }
        return pulled;
    }
}
