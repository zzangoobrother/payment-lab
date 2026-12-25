package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.DepositRecordRepository;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.PayoutRecordRepository;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 입금 대사(설계 5.7). 지급 그룹을 판정표로 평가하고, 어느 지급 예정도 가리키지 않는 입금을 드러낸다. */
@Component
@Order(3)
public class DepositReconciler implements StageReconciler {

    private final PayoutGroupFactsReader reader;
    private final DepositRecordRepository deposits;
    private final PayoutRecordRepository payouts;
    private final FeePolicyReader feePolicies;
    private final IssueRecorder recorder;

    public DepositReconciler(PayoutGroupFactsReader reader, DepositRecordRepository deposits,
            PayoutRecordRepository payouts, FeePolicyReader feePolicies, IssueRecorder recorder) {
        this.reader = reader;
        this.deposits = deposits;
        this.payouts = payouts;
        this.feePolicies = feePolicies;
        this.recorder = recorder;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        // 한 번의 대사는 모든 그룹에 같은 정책을 쓴다
        FeePolicy policy = feePolicies.active();
        for (PayoutGroupKey key : targets.payoutGroups()) {
            // 입금의 payout_ref만 가리키는 없는 그룹은 판정하지 않는다
            reader.detail(key, scope.today(), policy).ifPresent(detail -> recorder.apply(IssueStage.DEPOSIT,
                    SourceRef.of("PAYOUT", key.provider(), key.payoutGroupId()),
                    DepositRules.judgeGroup(detail.facts()), scope.businessDate(), scope.run()));
        }
        for (long depositId : targets.depositIds()) {
            reconcileDeposit(depositId, scope);
        }
    }

    private void reconcileDeposit(long depositId, ReconcileScope scope) {
        DepositRecord deposit = deposits.findLoadedById(depositId).orElseThrow(
                () -> new IllegalStateException("적재된 입금이 없습니다: depositId=" + depositId));
        // parse는 of가 만드는 형식만 받고 조회는 바이트로 비교하므로 payout_ref의 바이트 일치와 같다.
        // 결제사를 믿을 수 없어 입금 단위 이슈의 provider는 비운다
        Verdict verdict = PayoutRef.parse(deposit.payoutRef())
                .flatMap(key -> payouts.findLoadedByKey(key.provider(), key.payoutGroupId()))
                .<Verdict>map(payout -> new Verdict.Clear(SourceRef.of("PAYOUT_ID", payout.id())))
                .orElseGet(() -> new Verdict.Raise(IssueStatus.OPEN, null, deposit.amount().value(), null, null,
                        null));
        recorder.apply(IssueStage.DEPOSIT,
                SourceRef.of("DEPOSIT", deposit.bankAccountRef(), deposit.bankTransactionId()),
                Map.of(IssueType.UNMATCHED_DEPOSIT, verdict), scope.businessDate(), scope.run());
    }
}
