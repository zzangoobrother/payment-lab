package com.paymentlab.ops.application;

import com.paymentlab.ops.domain.OpsAuditLog;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.settlement.application.AdjustmentService;
import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.SettlementCloseAborter;
import com.paymentlab.settlement.domain.IssueClosure;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마감 운영 명령과 감사 로그를 한 트랜잭션으로 묶는다. 감사 로그 쓰기가 실패하면 명령도 롤백된다. 명령이 작업 시작
 * 잠금을 잡으므로 격리 수준은 READ_COMMITTED다.
 */
@Component
public class OpsSettlementCloseTransaction {

    private final FeePolicyRegistrar feePolicyRegistrar;
    private final IssueCloseService issueCloseService;
    private final SettlementCloseAborter closeAborter;
    private final AdjustmentService adjustmentService;
    private final OpsAuditLogRepository auditLogs;
    private final Clock clock;

    public OpsSettlementCloseTransaction(FeePolicyRegistrar feePolicyRegistrar, IssueCloseService issueCloseService,
            SettlementCloseAborter closeAborter, AdjustmentService adjustmentService, OpsAuditLogRepository auditLogs,
            Clock clock) {
        this.feePolicyRegistrar = feePolicyRegistrar;
        this.issueCloseService = issueCloseService;
        this.closeAborter = closeAborter;
        this.adjustmentService = adjustmentService;
        this.auditLogs = auditLogs;
        this.clock = clock;
    }

    /** 같은 내용의 재전송은 상태를 바꾸지 않으므로 새 버전일 때만 감사 로그를 남긴다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FeePolicyRegistrar.Registered registerFeePolicy(FeePolicyRegistrar.Registration registration,
            String operatorId) {
        FeePolicyRegistrar.Registered registered = feePolicyRegistrar.register(registration, operatorId);
        if (registered.created()) {
            auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.REGISTER_FEE_POLICY,
                    OpsAuditLog.FEE_POLICY_VERSION, registered.seq(), "NONE", "REGISTERED",
                    clock.instant().truncatedTo(ChronoUnit.MICROS)));
        }
        return registered;
    }

    /**
     * 종결의 첫 문장이 작업 시작 잠금이어야 하므로 그 앞에서 DB를 읽지 않는다.
     *
     * @param view 응답을 만든다. 커밋한 뒤에 읽으면 그 사이에 대사가 이슈를 다시 열 수 있어 같은 트랜잭션에서 부른다
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public <T> T closeIssue(long issueId, String reason, String adjustmentRef, String operatorId, Supplier<T> view) {
        IssueClosure closure = issueCloseService.close(issueId, reason, adjustmentRef, operatorId);
        auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.CLOSE_ISSUE, OpsAuditLog.RECONCILIATION_ISSUE, issueId,
                IssueStatus.OPEN.name(), IssueStatus.CLOSED.name(), closure.closedAt()));
        return view.get();
    }

    /**
     * 조정 기록의 첫 문장도 작업 시작 잠금이어야 한다. 재전송은 아무것도 바꾸지 않으므로 감사 로그를 남기지 않는다.
     *
     * @param view 응답을 만든다. 잠금을 쥔 같은 트랜잭션에서 불러야 들어간 회차를 읽는 사이에 포기가 끼어들지 않는다
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public <T> T recordAdjustment(AdjustmentService.Command command, String operatorId,
            Function<AdjustmentService.Recorded, T> view) {
        AdjustmentService.Recorded recorded = adjustmentService.record(command, operatorId);
        if (recorded.created()) {
            auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.RECORD_ADJUSTMENT,
                    OpsAuditLog.SETTLEMENT_ADJUSTMENT, recorded.adjustment().id(), "NONE", "RECORDED",
                    recorded.adjustment().createdAt()));
        }
        return view.apply(recorded);
    }

    /** 포기의 첫 문장도 작업 시작 잠금이어야 하므로 그 앞에서 DB를 읽지 않는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SettlementRun abortClose(long settlementRunId, String reason, String operatorId) {
        SettlementRun run = closeAborter.abort(settlementRunId, reason, operatorId);
        auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.ABORT_SETTLEMENT_CLOSE, OpsAuditLog.SETTLEMENT_RUN,
                settlementRunId, SettlementRunStatus.PREPARED.name(), SettlementRunStatus.ABORTED.name(),
                run.abortedAt()));
        return run;
    }
}
