package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 끝나지 않은 마감 회차의 포기(4c 설계 5.3). 항목과 행을 지우고 회차를 ABORTED로 남긴다. 대상 행은 남긴다. PREPARED
 * 회차가 있으면 다른 작업의 시작 트랜잭션이 롤백돼 죽은 실행의 중단 처리가 남지 않으므로, 포기가 직접 한다.
 */
@Component
public class SettlementCloseAborter {

    private final JobStartLock jobStartLock;
    private final SettlementRunRepository runs;
    private final SettlementItemRepository items;
    private final SettlementItemLineRepository lines;

    public SettlementCloseAborter(JobStartLock jobStartLock, SettlementRunRepository runs,
            SettlementItemRepository items, SettlementItemLineRepository lines) {
        this.jobStartLock = jobStartLock;
        this.runs = runs;
        this.items = items;
        this.lines = lines;
    }

    /**
     * @throws SettlementJobRunningException       lease가 남은 마감 실행이 있을 때
     * @throws SettlementCloseNotFoundException    회차가 없을 때
     * @throws SettlementCloseNotAbortableException 회차가 PREPARED가 아닐 때
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SettlementRun abort(long settlementRunId, String reason, String operatorId) {
        Instant now = jobStartLock.acquireAndAbandonExpired();
        if (jobStartLock.isRunning(JobType.CLOSE_SETTLEMENT)) {
            throw new SettlementJobRunningException("마감이 실행 중이라 회차를 포기할 수 없습니다");
        }
        SettlementRun run = runs.findForUpdateById(settlementRunId)
                .orElseThrow(() -> new SettlementCloseNotFoundException(settlementRunId));
        if (run.status() != SettlementRunStatus.PREPARED) {
            throw new SettlementCloseNotAbortableException(settlementRunId, run.status());
        }
        // 행이 항목을 참조하므로 행을 먼저 지운다
        lines.deleteByRunId(settlementRunId);
        items.deleteByRunId(settlementRunId);
        run.abort(operatorId, reason, now);
        return run;
    }
}
