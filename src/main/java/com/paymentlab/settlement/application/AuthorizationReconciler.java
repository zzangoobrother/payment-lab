package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.infrastructure.AuthorizationFactsReader;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 승인 대사(설계 5.7). 결제사 거래 내역과 내부 시도·원장을 키로 맞춘다. */
@Component
@Order(1)
public class AuthorizationReconciler implements StageReconciler {

    private final AuthorizationFactsReader reader;
    private final IssueRecorder recorder;

    private final SettlementProperties properties;

    public AuthorizationReconciler(AuthorizationFactsReader reader, IssueRecorder recorder,
            SettlementProperties properties) {
        this.reader = reader;
        this.recorder = recorder;
        this.properties = properties;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        AuthorizationFactsReader.LoadedTransactionDates loadedDates = reader.loadedTransactionDates();
        for (List<AuthKey> chunk : SqlBatches.split(targets.authKeys(), properties.reconcile().chunkSize())) {
            Map<AuthKey, AuthorizationFacts> facts = reader.readAll(chunk, scope, loadedDates);
            recorder.applyAll(IssueStage.AUTHORIZATION, chunk.stream()
                    .map(key -> new IssueRecorder.IssueUnit(
                            SourceRef.of(key.kind(), key.provider(), key.requestId()),
                            AuthorizationRules.judge(facts.get(key))))
                    .toList(), scope.businessDate(), scope.run());
        }
    }
}
