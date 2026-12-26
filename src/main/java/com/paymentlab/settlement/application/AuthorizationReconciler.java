package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.infrastructure.AuthorizationFactsReader;
import java.util.List;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 승인 대사(설계 5.7). 결제사 거래 내역과 내부 시도·원장을 키로 맞춘다. */
@Component
@Order(1)
public class AuthorizationReconciler implements StageReconciler {

    private final AuthorizationFactsReader reader;
    private final IssueRecorder recorder;

    public AuthorizationReconciler(AuthorizationFactsReader reader, IssueRecorder recorder) {
        this.reader = reader;
        this.recorder = recorder;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        AuthorizationFactsReader.LoadedTransactionDates loadedDates = reader.loadedTransactionDates();
        for (AuthKey key : targets.authKeys()) {
            AuthorizationFacts facts = reader.readAll(List.of(key), scope, loadedDates).get(key);
            recorder.apply(IssueStage.AUTHORIZATION, SourceRef.of(key.kind(), key.provider(), key.requestId()),
                    AuthorizationRules.judge(facts), scope.businessDate(), scope.run());
        }
    }
}
