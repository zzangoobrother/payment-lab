package com.paymentlab.ops.application;

import com.paymentlab.ops.domain.OpsAuditLog;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.outbox.infrastructure.OutboxStore.EventRow;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 격리됐거나 이미 보낸 결제 이벤트를 다시 보내게 한다(Phase 6c 설계 5.8). 본문은 고치지 않는다.
 * 전송을 켜지 않은 앱에도 있다.
 */
@Service
public class OpsOutboxService {

    private static final String PENDING = "PENDING";

    private final OutboxStore store;
    private final OpsAuditLogRepository auditLogs;
    private final Clock clock;

    public OpsOutboxService(OutboxStore store, OpsAuditLogRepository auditLogs, Clock clock) {
        this.store = store;
        this.auditLogs = auditLogs;
        this.clock = clock;
    }

    /**
     * 이벤트 행만 잠그고 상태를 본 뒤 PENDING으로 돌린다. 감사 로그는 바꾼 때만 같은 트랜잭션에 남긴다.
     * 선점도 지우므로 옛 작업자의 늦은 결과는 무시된다.
     */
    @Transactional
    public OutboxEventView retry(long id, String operatorId) {
        EventRow event = store.findForUpdate(id)
                .orElseThrow(() -> new OpsException(OpsErrorCode.OUTBOX_EVENT_NOT_FOUND));
        if (PENDING.equals(event.state())) {
            throw new OpsException(OpsErrorCode.OUTBOX_EVENT_PENDING);
        }
        // 잠금을 얻은 뒤의 시각을 DATETIME(6)에 맞춰 자른다
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        store.requeue(id, now);
        auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.RETRY_OUTBOX_EVENT, OpsAuditLog.OUTBOX_EVENT, id,
                event.state(), PENDING, now));
        return new OutboxEventView(event.id(), event.eventId(), event.paymentId(), event.sequence(),
                event.eventType(), PENDING, 0, event.lastResult(), event.createdAt(), null);
    }
}
