package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 작업 시작 잠금. 작업 시작과, 작업 시작과 겹치면 안 되는 운영 명령을 한 줄로 세운다. 호출자의 트랜잭션에서 첫
 * 문장으로 잡으며 그 트랜잭션이 끝날 때 풀린다. 시각은 잠금을 잡은 뒤에 구하므로, 호출자는 시각을 따로 받지 않고
 * 돌려받은 시각을 기록에 쓴다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class JobStartLock {

    private final SettlementJobRunRepository repository;
    private final Clock clock;

    public JobStartLock(SettlementJobRunRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** @return 잠금을 잡은 뒤의 지금 시각(마이크로초) */
    public Instant acquire() {
        repository.lockJobStart();
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * 잠금을 잡고 lease가 지난 RUNNING 실행을 ABANDONED로 바꾼다. 잠금을 기다리는 동안 지난 lease도 만료로 본다.
     *
     * @return 잠금을 잡은 뒤의 지금 시각(마이크로초)
     */
    public Instant acquireAndAbandonExpired() {
        Instant now = acquire();
        for (long expiredId : repository.findExpiredRunningIds(now)) {
            // 잠근 뒤 다시 확인한다. 그 사이 실행이 lease를 연장했거나 끝났을 수 있다
            repository.findForUpdateById(expiredId)
                    .filter(run -> run.isExpired(now))
                    .ifPresent(run -> run.abandon(now));
        }
        return now;
    }

    /** 그 종류의 RUNNING 실행이 있으면 true. */
    public boolean isRunning(JobType type) {
        return repository.findByStatus(JobRunStatus.RUNNING).stream().anyMatch(run -> run.jobType() == type);
    }
}
