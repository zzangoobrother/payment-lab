package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.SnapshotHash;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.TargetKind;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

/** 저장된 회차·항목·행에서 해시의 입력을 읽는다(4c 설계 5.7). 원천이나 지금의 정책은 읽지 않는다. */
@Repository
public class SnapshotReader {

    private final SettlementRunRepository runs;
    private final SettlementItemRepository items;
    private final SettlementItemLineRepository lines;

    public SnapshotReader(SettlementRunRepository runs, SettlementItemRepository items,
            SettlementItemLineRepository lines) {
        this.runs = runs;
        this.items = items;
        this.lines = lines;
    }

    public record Snapshot(SnapshotHash.Run run, List<SnapshotHash.Group> groups,
            List<SnapshotHash.Adjustment> adjustments) {
    }

    public Snapshot read(long settlementRunId) {
        SettlementRun run = runs.findById(settlementRunId).orElseThrow();
        List<SettlementItem> stored = items.findByRunIdOrderById(settlementRunId);
        Map<Long, List<SettlementItemLine>> linesByItem =
                lines.findByItemIdInOrderById(stored.stream().map(SettlementItem::id).toList()).stream()
                        .collect(Collectors.groupingBy(SettlementItemLine::itemId));
        return new Snapshot(new SnapshotHash.Run(run.businessDate(), run.revision(), run.policyVersion()),
                stored.stream()
                        .filter(item -> item.kind() == TargetKind.GROUP)
                        .map(item -> group(item, linesByItem.getOrDefault(item.id(), List.of())))
                        .toList(),
                stored.stream()
                        .filter(item -> item.kind() == TargetKind.ADJUSTMENT)
                        .map(item -> new SnapshotHash.Adjustment(item.adjustmentRef(), item.provider(),
                                item.payoutGroupId(), item.externalAcquisitionId(), item.amount(), item.reason()))
                        .toList());
    }

    private static SnapshotHash.Group group(SettlementItem item, List<SettlementItemLine> lines) {
        return new SnapshotHash.Group(item.provider(), item.payoutGroupId(), item.expectedDate(),
                item.payoutStatus(), item.purchaseSum(), item.refundSum(), item.ourNet(), item.feeRate(),
                item.ourFee(), item.payoutNet(), item.payoutFee(), item.payoutGross(), item.expectedDeposit(),
                item.closedIssueCount(),
                lines.stream()
                        .map(line -> new SnapshotHash.Line(line.externalAcquisitionId(), line.requestId(),
                                line.kind(), line.resultAmount(), line.requestAmount(), line.counted(),
                                line.exclusion()))
                        .toList());
    }
}
