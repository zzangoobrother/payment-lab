package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AcquisitionFacts;
import com.paymentlab.settlement.application.AcquisitionFacts.RequestView;
import com.paymentlab.settlement.application.AcquisitionFacts.ResultView;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.CardEntry;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

/** 매입 대사 단위의 입력을 읽는다. 결제 테이블은 잠금 없이 읽기만 한다. */
@Repository
public class AcquisitionFactsReader {

    private final CardLedgerReader ledger;
    private final AcquisitionRequestReader requests;
    private final AcquisitionRecordReader records;
    private final BusinessCalendar calendar;
    private final SettlementProperties properties;

    public AcquisitionFactsReader(CardLedgerReader ledger, AcquisitionRequestReader requests,
            AcquisitionRecordReader records, BusinessCalendar calendar, SettlementProperties properties) {
        this.ledger = ledger;
        this.requests = requests;
        this.records = records;
        this.calendar = calendar;
        this.properties = properties;
    }

    /**
     * 원장 ID → 입력. 요청한 순서다. 원장 → 청구 → 취소 원장 → 결과 순으로 읽는다.
     *
     * @throws IllegalStateException 없는 원장이 있으면
     */
    public Map<Long, AcquisitionFacts> readAll(Collection<Long> entryIds, LocalDate today) {
        Map<Long, CardEntry> entries = ledger.findEntries(entryIds);
        for (long entryId : entryIds) {
            if (!entries.containsKey(entryId)) {
                throw new IllegalStateException("카드 원장이 없습니다: entryId=" + entryId);
            }
        }
        Map<Long, AcquisitionRequestReader.Row> requestsByEntry = requests.byEntryIds(entryIds);
        Map<Long, Long> cancelEntryIds = ledger.findCancelEntryIds(
                entries.values().stream().map(CardEntry::legId).toList());
        Map<String, Map<String, List<AcquisitionRecordReader.Row>>> results = results(requestsByEntry.values());

        Map<Long, AcquisitionFacts> facts = new LinkedHashMap<>();
        for (long entryId : entryIds) {
            CardEntry entry = entries.get(entryId);
            AcquisitionRequestReader.Row request = requestsByEntry.get(entryId);
            facts.put(entryId, new AcquisitionFacts(entryId, entry.paymentId(), entry.provider(), entry.action(),
                    calendar.dateOf(entry.createdAt()), entry.authorizationExtTxId(), view(request),
                    cancelEntryIds.get(entry.legId()), views(request, results), today,
                    properties.acquisitionDueDays()));
        }
        return facts;
    }

    /** 결제사 → 요청 ID → 결과. 결과는 청구의 결제사와 요청 ID로 찾는다. */
    private Map<String, Map<String, List<AcquisitionRecordReader.Row>>> results(
            Collection<AcquisitionRequestReader.Row> found) {
        Map<String, List<String>> requestIds = found.stream().collect(Collectors.groupingBy(
                AcquisitionRequestReader.Row::provider, LinkedHashMap::new,
                Collectors.mapping(AcquisitionRequestReader.Row::requestId, Collectors.toCollection(ArrayList::new))));
        Map<String, Map<String, List<AcquisitionRecordReader.Row>>> results = new HashMap<>();
        requestIds.forEach((provider, ids) -> results.put(provider, records.loadedByRequestIds(provider, ids)));
        return results;
    }

    private static RequestView view(AcquisitionRequestReader.Row request) {
        return request == null ? null
                : new RequestView(request.kind(), request.status(), request.rejectCode(), request.amount(),
                        request.status().isSent(request.submitCount()),
                        request.status().isUnsent(request.submitCount()));
    }

    /** 청구가 없는 원장에는 결과가 없다. 대응 청구가 없는 결과는 ACQREC 단위가 본다. */
    private static List<ResultView> views(AcquisitionRequestReader.Row request,
            Map<String, Map<String, List<AcquisitionRecordReader.Row>>> results) {
        if (request == null) {
            return List.of();
        }
        return results.get(request.provider()).getOrDefault(request.requestId(), List.of()).stream()
                .map(record -> new ResultView(record.id(), record.externalAcquisitionId(), record.kind().name(),
                        record.amount(), record.status(), record.businessDate(), record.precededSubmission(),
                        record.originalExtTxId(), record.payoutGroupId()))
                .toList();
    }
}
