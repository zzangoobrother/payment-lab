package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import com.paymentlab.settlement.infrastructure.SnapshotReader;
import java.time.Clock;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마감의 확정(4c 설계 5.3 "종료 트랜잭션"). 저장된 항목·행으로 해시를 구해 회차를 CLOSED로 바꾼다. 실행의 성공
 * 표시와 함께 커밋돼야 하므로 실행기의 종료 트랜잭션 안에서 부른다.
 */
@Component
public class CloseFinisher {

    private final SettlementRunRepository runs;
    private final SettlementRunTargetRepository targets;
    private final SnapshotReader snapshotReader;
    private final Clock clock;

    public CloseFinisher(SettlementRunRepository runs, SettlementRunTargetRepository targets,
            SnapshotReader snapshotReader, Clock clock) {
        this.runs = runs;
        this.targets = targets;
        this.snapshotReader = snapshotReader;
        this.clock = clock;
    }

    /** 요약에 그 회차의 구성 거래 행 수를 더한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void finish(RunContext run, long settlementRunId) {
        SettlementRun settlementRun = runs.findForUpdateById(settlementRunId).orElseThrow();
        if (targets.countByRunIdAndDispositionAndProcessed(settlementRunId, TargetDisposition.INCLUDED, false) > 0) {
            throw new IllegalStateException("처리하지 않은 대상이 남아 확정할 수 없습니다: " + settlementRunId);
        }
        SnapshotReader.Snapshot snapshot = snapshotReader.read(settlementRunId);
        settlementRun.close(SnapshotHash.of(snapshot.run(), snapshot.groups(), snapshot.adjustments()),
                snapshot.groups().size() + snapshot.adjustments().size(), clock.instant());
        run.counters().add("lines", snapshot.groups().stream().mapToLong(group -> group.lines().size()).sum());
    }
}
