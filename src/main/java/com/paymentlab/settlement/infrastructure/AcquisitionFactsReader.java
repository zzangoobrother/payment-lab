package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AcquisitionFacts;
import com.paymentlab.settlement.application.AcquisitionFacts.RequestView;
import com.paymentlab.settlement.application.AcquisitionFacts.ResultView;
import com.paymentlab.settlement.application.ReconcileScope;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.CardEntry;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 매입 대사 단위 하나의 입력을 읽는다. 결제 테이블은 잠금 없이 읽기만 한다. */
@Repository
public class AcquisitionFactsReader {

    private final CardLedgerReader ledger;
    private final AcquisitionRequestRepository requests;
    private final AcquisitionRecordRepository records;
    private final BusinessCalendar calendar;
    private final SettlementProperties properties;

    public AcquisitionFactsReader(CardLedgerReader ledger, AcquisitionRequestRepository requests,
            AcquisitionRecordRepository records, BusinessCalendar calendar, SettlementProperties properties) {
        this.ledger = ledger;
        this.requests = requests;
        this.records = records;
        this.calendar = calendar;
        this.properties = properties;
    }

    public AcquisitionFacts read(long entryId, ReconcileScope scope) {
        return read(entryId, scope.today());
    }

    /** 대사 실행 밖의 조회가 쓴다. */
    public AcquisitionFacts read(long entryId, LocalDate today) {
        CardEntry entry = ledger.findEntry(entryId).orElseThrow(
                () -> new IllegalStateException("카드 원장이 없습니다: entryId=" + entryId));
        AcquisitionRequest request = requests.findByPaymentEntryId(entryId).orElse(null);
        return new AcquisitionFacts(entryId, entry.paymentId(), entry.provider(), entry.action(),
                calendar.dateOf(entry.createdAt()), entry.authorizationExtTxId(), view(request),
                ledger.findCancelEntryId(entry.legId()).orElse(null), results(request), today,
                properties.acquisitionDueDays());
    }

    private static RequestView view(AcquisitionRequest request) {
        return request == null ? null
                : new RequestView(request.kind(), request.status(), request.rejectCode(), request.amount(),
                        request.isSent(), request.isUnsent());
    }

    /** 청구가 없는 원장에는 결과가 없다. 대응 청구가 없는 결과는 ACQREC 단위가 본다. */
    private List<ResultView> results(AcquisitionRequest request) {
        if (request == null) {
            return List.of();
        }
        return records.findLoadedByProviderAndRequestId(request.provider(), request.requestId()).stream()
                .map(record -> new ResultView(record.id(), record.externalAcquisitionId(), record.kind().name(),
                        record.amount(), record.status(), record.businessDate(), record.precededSubmission(),
                        record.originalExtTxId(), record.payoutGroupId()))
                .toList();
    }
}
