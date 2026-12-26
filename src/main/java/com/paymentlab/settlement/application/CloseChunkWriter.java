package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunTarget;
import com.paymentlab.settlement.domain.TargetKind;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineWriter;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunTargetRepository;
import java.time.Clock;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마감의 청크 트랜잭션(4c 설계 5.3). 준비 때 고정한 대상을 확정 항목으로 옮긴다. 항목·행의 삽입과 대상의 처리
 * 표시는 함께 커밋되므로, 중단한 뒤 다시 부르면 남은 대상부터 이어 간다.
 */
@Component
public class CloseChunkWriter {

    private final RunGuard guard;
    private final SettlementRunRepository runs;
    private final SettlementRunTargetRepository targets;
    private final SettlementItemRepository items;
    private final SettlementItemLineRepository lines;
    private final SettlementItemLineWriter lineWriter;
    private final SettlementAdjustmentRepository adjustments;
    private final FeePolicyReader feePolicies;
    private final PayoutGroupFactsReader payoutGroupFacts;
    private final SettlementProperties properties;
    private final BusinessCalendar calendar;
    private final Clock clock;
    private final SettlementHooks hooks;

    public CloseChunkWriter(RunGuard guard, SettlementRunRepository runs, SettlementRunTargetRepository targets,
            SettlementItemRepository items, SettlementItemLineRepository lines,
            SettlementItemLineWriter lineWriter, SettlementAdjustmentRepository adjustments,
            FeePolicyReader feePolicies, PayoutGroupFactsReader payoutGroupFacts, SettlementProperties properties,
            BusinessCalendar calendar, Clock clock, SettlementHooks hooks) {
        this.guard = guard;
        this.runs = runs;
        this.targets = targets;
        this.items = items;
        this.lines = lines;
        this.lineWriter = lineWriter;
        this.adjustments = adjustments;
        this.feePolicies = feePolicies;
        this.payoutGroupFacts = payoutGroupFacts;
        this.properties = properties;
        this.calendar = calendar;
        this.clock = clock;
        this.hooks = hooks;
    }

    /**
     * @return 처리한 대상 수. 남은 것이 없으면 0
     * @throws RunLostException 실행이 중단 처리됐을 때
     */
    @Transactional
    public int writeNext(RunContext run, long settlementRunId, int chunkIndex) {
        guard.requireOwned(run);
        List<SettlementRunTarget> chunk = targets.findNextUnprocessed(settlementRunId,
                PageRequest.of(0, properties.close().chunkSize()));
        if (chunk.isEmpty()) {
            return 0;
        }
        SettlementRun settlementRun = runs.findById(settlementRunId).orElseThrow();
        for (SettlementRunTarget target : chunk) {
            if (target.kind() == TargetKind.GROUP) {
                writeGroup(settlementRun, target);
            } else {
                writeAdjustment(settlementRunId, target);
            }
            target.markProcessed();
        }
        hooks.beforeCloseChunkCommit(settlementRunId, chunkIndex);
        // 트랜잭션이 lease보다 길었어도 커밋한 뒤에 만료로 보이지 않게 마지막에 다시 잡는다
        guard.renewLease(run);
        return chunk.size();
    }

    private void writeGroup(SettlementRun settlementRun, SettlementRunTarget target) {
        PayoutGroupKey key = new PayoutGroupKey(target.provider(), target.payoutGroupId());
        FeePolicy policy = feePolicies.byVersion(settlementRun.policyVersion()).orElseThrow();
        PayoutGroupDetail detail = payoutGroupFacts.detail(key, calendar.today(clock), policy)
                .orElseThrow(() -> changed(target));
        PayoutGroupFacts.PayoutView payout = detail.facts().payout();
        SnapshotAmounts amounts = SnapshotAmounts.of(detail.facts(), detail.members());
        if (payout == null || !amounts.complete()) {
            throw changed(target);
        }
        SettlementItem item = items.save(SettlementItem.group(settlementRun.id(),
                new SettlementItem.GroupValues(key.provider(), key.payoutGroupId(), payout.expectedDate(),
                        payout.status(), amounts.purchaseSum(), amounts.refundSum(), amounts.ourNet(),
                        policy.version(), detail.facts().feeRate(), amounts.ourFee(), payout.netAmount(),
                        payout.feeAmount(), amounts.payoutGross(), amounts.expectedDeposit(),
                        target.closedIssueCount()),
                clock.instant()));
        lineWriter.insertAll(item.id(), detail.members().stream().map(CloseChunkWriter::line).toList());
    }

    /** 준비 단계가 거른 상태이므로 여기서 만나면 그 뒤에 입력이 바뀐 것이다. */
    private static IllegalStateException changed(SettlementRunTarget target) {
        return new IllegalStateException("준비한 뒤 지급 그룹의 입력이 바뀌었습니다: " + target.sourceRef());
    }

    private static SettlementItemLine.Values line(Member member) {
        return new SettlementItemLine.Values(member.externalAcquisitionId(), member.requestId(), member.kind(),
                member.resultAmount(), member.requestAmount(), member.entryId(), member.paymentId(),
                member.counted(), member.exclusion() == null ? null : member.exclusion().name(), member.recordId());
    }

    private void writeAdjustment(long settlementRunId, SettlementRunTarget target) {
        SettlementAdjustment adjustment = adjustments.findById(target.adjustmentId()).orElseThrow();
        SettlementItem adjusted = items.findById(adjustment.targetItemId()).orElseThrow();
        String externalAcquisitionId = adjustment.targetLineId() == null ? null
                : lines.findById(adjustment.targetLineId()).orElseThrow().externalAcquisitionId();
        items.save(SettlementItem.adjustment(settlementRunId, adjustment, adjusted.provider(),
                adjusted.payoutGroupId(), externalAcquisitionId, clock.instant()));
    }
}
