package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueClosure;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.infrastructure.IssueClosureRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 이슈 수동 종결(4c 설계 5.6). */
@Service
public class IssueCloseService {

    private final JobStartLock jobStartLock;
    private final ReconciliationIssueRepository issues;
    private final SettlementAdjustmentRepository adjustments;
    private final IssueClosureRepository closures;

    public IssueCloseService(JobStartLock jobStartLock, ReconciliationIssueRepository issues,
            SettlementAdjustmentRepository adjustments, IssueClosureRepository closures) {
        this.jobStartLock = jobStartLock;
        this.issues = issues;
        this.adjustments = adjustments;
        this.closures = closures;
    }

    /**
     * OPEN 이슈를 종결하고 종결 기록을 남긴다. 대사가 같은 이슈 행을 쓰므로, 작업 시작 잠금 아래에서 대사가 실행
     * 중이 아닌지 확인하고 같은 트랜잭션에서 종결한다.
     *
     * @param adjustmentRef 관련 조정이 없으면 null. 조정의 대상과 이슈의 관계는 확인하지 않는다
     * @throws SettlementJobRunningException 대사가 실행 중일 때
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssueClosure close(long issueId, String reason, String adjustmentRef, String operatorId) {
        Instant now = jobStartLock.acquireAndAbandonExpired();
        if (jobStartLock.isRunning(JobType.RECONCILE)) {
            throw new SettlementJobRunningException("대사가 실행 중이라 이슈를 종결할 수 없습니다: " + issueId);
        }
        ReconciliationIssue issue = issues.findForUpdateById(issueId)
                .orElseThrow(() -> new IssueNotFoundException(issueId));
        if (issue.status() != IssueStatus.OPEN) {
            throw new IssueNotOpenException(issueId, issue.status());
        }
        Long adjustmentId = adjustmentRef == null ? null : adjustments.findByAdjustmentRef(adjustmentRef)
                .map(SettlementAdjustment::id)
                .orElseThrow(() -> new AdjustmentNotFoundException(adjustmentRef));
        IssueClosure closure = closures.save(IssueClosure.of(issueId, issue.expectedAmount(), issue.actualAmount(),
                reason, adjustmentId, operatorId, now));
        issue.closeManually(SourceRef.of("CLOSURE", closure.id()), now);
        return closure;
    }
}
