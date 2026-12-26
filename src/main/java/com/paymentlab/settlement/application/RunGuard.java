package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SettlementJobRun;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실행 소유 확인(설계 5.8). 실행 중의 모든 쓰기 트랜잭션은 맨 앞에서 requireOwned를 부른다.
 * 실행 행을 잠근 채로 쓰므로 ABANDONED로 바꾸는 쪽과 직렬화된다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class RunGuard {

    private final SettlementJobRunRepository repository;
    private final SettlementProperties properties;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public RunGuard(SettlementJobRunRepository repository, SettlementProperties properties, JsonMapper jsonMapper,
            Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /** 실행이 아직 RUNNING인지 확인하고 lease를 연장한다. 아니면 RunLostException. */
    public void requireOwned(RunContext run) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        lockRunning(run).extendLease(now.plus(properties.job().lease()));
    }

    /** 이미 잠근 실행 행의 lease를 지금부터 다시 잡는다. 긴 트랜잭션이 커밋 직전에 부른다(5c 설계 5.6). */
    public void renewLease(RunContext run) {
        requireOwned(run);
    }

    /** 지금까지의 처리 건수를 요약에 적는다. 건수를 올린 트랜잭션이 커밋 직전에 부른다. */
    public void saveProgress(RunContext run) {
        lockRunning(run).recordSummary(jsonMapper.writeValueAsString(run.counters().snapshot()));
    }

    private SettlementJobRun lockRunning(RunContext run) {
        return repository.findForUpdateById(run.runId())
                .filter(SettlementJobRun::isRunning)
                .orElseThrow(() -> new RunLostException(run.runId()));
    }
}
