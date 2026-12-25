package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 확정한 그룹에 대한 조정 기록(4c 설계 5.8). 조정은 대상 항목을 바꾸지 않고 다음 마감 회차의 항목이 된다. */
@Service
public class AdjustmentService {

    private final JobStartLock jobStartLock;
    private final SettlementItemRepository items;
    private final SettlementItemLineRepository lines;
    private final SettlementAdjustmentRepository adjustments;

    public AdjustmentService(JobStartLock jobStartLock, SettlementItemRepository items,
            SettlementItemLineRepository lines, SettlementAdjustmentRepository adjustments) {
        this.jobStartLock = jobStartLock;
        this.items = items;
        this.lines = lines;
        this.adjustments = adjustments;
    }

    /**
     * @param externalAcquisitionId 그룹 전체에 대한 조정이면 null
     * @param amount                부호 있는 원 단위이며 0이 아니다
     */
    public record Command(String adjustmentRef, String provider, String payoutGroupId, String externalAcquisitionId,
            long amount, String reason) {
    }

    /** @param created 이번에 기록했으면 true. 같은 내용의 재전송이면 false */
    public record Recorded(SettlementAdjustment adjustment, boolean created) {
    }

    /**
     * 작업 시작 잠금 아래에서 기록하므로 같은 조정 참조의 동시 요청은 한 줄로 서고, 뒤의 요청은 앞의 조정을 본다.
     *
     * @throws SettlementItemNotFoundException 확정한 그룹 항목이나 그 항목의 구성 거래가 없을 때
     * @throws AdjustmentRefConflictException  같은 조정 참조가 다른 내용으로 있을 때. 실행자는 비교하지 않는다
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Recorded record(Command command, String operatorId) {
        Instant now = jobStartLock.acquire();
        SettlementItem item = items.findClosedGroupItem(command.provider(), command.payoutGroupId())
                .orElseThrow(() -> notFound(command));
        Long lineId = command.externalAcquisitionId() == null ? null
                : lines.findByItemIdAndExternalAcquisitionId(item.id(), command.externalAcquisitionId())
                        .map(SettlementItemLine::id)
                        .orElseThrow(() -> notFound(command));
        Optional<SettlementAdjustment> existing = adjustments.findByAdjustmentRef(command.adjustmentRef());
        if (existing.isPresent()) {
            SettlementAdjustment recorded = existing.get();
            if (recorded.targetItemId() != item.id() || !Objects.equals(recorded.targetLineId(), lineId)
                    || recorded.amount() != command.amount() || !recorded.reason().equals(command.reason())) {
                throw new AdjustmentRefConflictException(command.adjustmentRef());
            }
            return new Recorded(recorded, false);
        }
        return new Recorded(adjustments.save(SettlementAdjustment.record(command.adjustmentRef(), item.id(), lineId,
                command.amount(), command.reason(), operatorId, now)), true);
    }

    private static SettlementItemNotFoundException notFound(Command command) {
        return new SettlementItemNotFoundException(command.provider(), command.payoutGroupId());
    }
}
