package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.AcquisitionFactsReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 매입 대사(설계 5.7). 카드 원장의 청구와 매입 결과를 맞추고, 대응 청구가 없는 결과를 드러낸다. */
@Component
@Order(2)
public class AcquisitionReconciler implements StageReconciler {

    private final AcquisitionFactsReader reader;
    private final AcquisitionRecordReader records;
    private final AcquisitionRequestReader requests;
    private final IssueRecorder recorder;

    public AcquisitionReconciler(AcquisitionFactsReader reader, AcquisitionRecordReader records,
            AcquisitionRequestReader requests, IssueRecorder recorder) {
        this.reader = reader;
        this.records = records;
        this.requests = requests;
        this.recorder = recorder;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        for (long entryId : targets.entryIds()) {
            AcquisitionFacts facts = reader.readAll(List.of(entryId), scope.today()).get(entryId);
            recorder.apply(IssueStage.ACQUISITION, SourceRef.of("ENTRY", entryId), AcquisitionRules.judge(facts),
                    scope.businessDate(), scope.run());
        }
        for (long recordId : targets.orphanAcquisitionRecordIds()) {
            reconcileOrphan(recordId, scope);
        }
    }

    /** 목록의 결과에 그사이 청구가 생겼을 수 있으므로 다시 조회해 판정한다. */
    private void reconcileOrphan(long recordId, ReconcileScope scope) {
        AcquisitionRecordReader.Row record = records.loadedByIds(List.of(recordId)).get(recordId);
        if (record == null) {
            throw new IllegalStateException("적재된 매입 결과가 없습니다: recordId=" + recordId);
        }
        AcquisitionRequestReader.Row request = requests.byRequestIds(List.of(record.requestId()))
                .get(record.requestId());
        boolean matched = request != null && request.provider().equals(record.provider());
        Verdict verdict = matched
                ? new Verdict.Clear(SourceRef.of("ACQREQ", record.requestId()))
                : new Verdict.Raise(IssueStatus.OPEN, null, null, null, record.provider(), null);
        recorder.apply(IssueStage.ACQUISITION,
                SourceRef.of("ACQREC", record.provider(), record.externalAcquisitionId()),
                Map.of(IssueType.UNEXPECTED_ACQUISITION, verdict), scope.businessDate(), scope.run());
    }
}
