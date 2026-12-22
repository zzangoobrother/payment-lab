package com.paymentlab.ops.application;

import com.paymentlab.ops.domain.OpsAuditLog;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.EarnResult;
import com.paymentlab.point.application.PointEarnService;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 적립과 감사 로그를 한 트랜잭션으로 묶는다. 감사 로그 쓰기가 실패하면 적립도 롤백된다. */
@Component
public class OpsPointEarnTransaction {

    private static final String BEFORE = "NONE";
    private static final String AFTER = "EARNED";

    private final PointEarnService earnService;
    private final OpsAuditLogRepository auditLogs;

    public OpsPointEarnTransaction(PointEarnService earnService, OpsAuditLogRepository auditLogs) {
        this.earnService = earnService;
        this.auditLogs = auditLogs;
    }

    /** 재생은 상태를 바꾸지 않으므로 신규 적립일 때만 감사 로그를 남긴다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public EarnResult earn(EarnCommand command, String operatorId, Instant now) {
        EarnResult result = earnService.earn(command, now);
        if (!result.replayed()) {
            auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.EARN_POINTS, OpsAuditLog.POINT_LOT,
                    result.lotId(), BEFORE, AFTER, now));
        }
        return result;
    }
}
