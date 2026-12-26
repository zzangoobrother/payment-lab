package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.AcquisitionFactsReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import com.paymentlab.settlement.infrastructure.SqlBatches;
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

    private final SettlementProperties properties;

    public AcquisitionReconciler(AcquisitionFactsReader reader, AcquisitionRecordReader records,
            AcquisitionRequestReader requests, IssueRecorder recorder, SettlementProperties properties) {
        this.reader = reader;
        this.records = records;
        this.requests = requests;
        this.recorder = recorder;
        this.properties = properties;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        int chunkSize = properties.reconcile().chunkSize();
        for (List<Long> chunk : SqlBatches.split(targets.entryIds(), chunkSize)) {
            Map<Long, AcquisitionFacts> facts = reader.readAll(chunk, scope.today());
            apply(chunk.stream()
                    .map(entryId -> new IssueRecorder.IssueUnit(SourceRef.of("ENTRY", entryId),
                            AcquisitionRules.judge(facts.get(entryId))))
                    .toList(), scope);
        }
        for (List<Long> chunk : SqlBatches.split(targets.orphanAcquisitionRecordIds(), chunkSize)) {
            apply(orphanUnits(chunk), scope);
        }
    }

    /** 목록의 결과에 그사이 청구가 생겼을 수 있으므로 다시 조회해 판정한다. */
    private List<IssueRecorder.IssueUnit> orphanUnits(List<Long> recordIds) {
        Map<Long, AcquisitionRecordReader.Row> found = records.loadedByIds(recordIds);
        Map<String, AcquisitionRequestReader.Row> matching = requests.byRequestIds(
                found.values().stream().map(AcquisitionRecordReader.Row::requestId).toList());
        return recordIds.stream().map(recordId -> {
            AcquisitionRecordReader.Row record = found.get(recordId);
            if (record == null) {
                throw new IllegalStateException("적재된 매입 결과가 없습니다: recordId=" + recordId);
            }
            return orphanUnit(record, matching.get(record.requestId()));
        }).toList();
    }

    /** @param request 요청 ID가 같은 청구. 없으면 null */
    private static IssueRecorder.IssueUnit orphanUnit(AcquisitionRecordReader.Row record,
            AcquisitionRequestReader.Row request) {
        boolean matched = request != null && request.provider().equals(record.provider());
        Verdict verdict = matched
                ? new Verdict.Clear(SourceRef.of("ACQREQ", record.requestId()))
                : new Verdict.Raise(IssueStatus.OPEN, null, null, null, record.provider(), null);
        return new IssueRecorder.IssueUnit(
                SourceRef.of("ACQREC", record.provider(), record.externalAcquisitionId()),
                Map.of(IssueType.UNEXPECTED_ACQUISITION, verdict));
    }

    private void apply(List<IssueRecorder.IssueUnit> units, ReconcileScope scope) {
        recorder.applyAll(IssueStage.ACQUISITION, units, scope.businessDate(), scope.run());
    }
}
