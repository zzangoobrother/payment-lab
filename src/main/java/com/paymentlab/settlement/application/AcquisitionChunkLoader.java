package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.ParsedSourceFile.AcquisitionRow;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import com.paymentlab.settlement.infrastructure.SourceRecordWriter;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import com.paymentlab.shared.money.Money;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 매입 결과 청크 하나를 적재한다(5c 설계 5.7). 기존 레코드는 유일 키로 한 번에 읽고, 새 행의 청구만 한 번에 잠가
 * 읽은 뒤, 새 행을 끝에 한 번에 넣는다. 판정은 줄 순서대로 하며, 같은 청크의 앞 줄은 기존 레코드로 본다.
 */
@Component
class AcquisitionChunkLoader {

    private final AcquisitionRecordRepository acquisitions;
    private final AcquisitionRequestReader requests;
    private final SourceRecordWriter writer;
    private final IssueRecorder issueRecorder;

    AcquisitionChunkLoader(AcquisitionRecordRepository acquisitions, AcquisitionRequestReader requests,
            SourceRecordWriter writer, IssueRecorder issueRecorder) {
        this.acquisitions = acquisitions;
        this.requests = requests;
        this.writer = writer;
        this.issueRecorder = issueRecorder;
    }

    /** 호출자의 청크 트랜잭션 안에서만 부른다. 실행 소유는 호출자가 이미 확인했다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChunkTally load(ParsedSourceFile parsed, List<AcquisitionRow> rows, long importFileId, RunContext run) {
        String provider = parsed.source();
        Map<String, AcquisitionRecord> known = existing(provider, rows);
        // 청구 전송(TX-A)도 같은 행을 잠그므로 결과 적재와 전송의 선후가 정해진다(설계 5.4)
        Map<String, Integer> submitCounts = requests.lockSubmitCounts(provider, newRequestIds(rows, known));
        List<AcquisitionRecord> added = new ArrayList<>();
        int inserted = 0;
        int duplicates = 0;
        int conflicts = 0;
        for (AcquisitionRow row : rows) {
            Money amount = Money.won(row.amount());
            AcquisitionKind kind = AcquisitionKind.valueOf(row.kind());
            AcquisitionRecord existing = known.get(row.externalAcquisitionId());
            if (existing == null) {
                // 대응 청구가 없어도 보내기 전에 받은 결과다
                boolean preceded = submitCounts.getOrDefault(row.requestId(), 0) == 0;
                AcquisitionRecord record = new AcquisitionRecord(provider, row.externalAcquisitionId(),
                        row.requestId(), kind, amount, row.status(), row.rejectCode(), row.acquiredAt(),
                        row.acquisitionDate(), preceded, row.originalExtTxId(), row.payoutGroupId(), importFileId,
                        row.lineNo());
                known.put(row.externalAcquisitionId(), record);
                added.add(record);
                inserted++;
                continue;
            }
            // 이 파일이 끊기기 전에 넣은 행이다
            if (existing.isFrom(importFileId, row.lineNo())) {
                inserted++;
                continue;
            }
            List<String> differing = existing.differingFields(row.requestId(), kind, row.status(), row.rejectCode(),
                    row.acquiredAt(), row.acquisitionDate(), row.originalExtTxId(), row.payoutGroupId());
            if (differing.isEmpty() && existing.amount().equals(amount)) {
                duplicates++;
                continue;
            }
            issueRecorder.recordConflict(SourceType.ACQUISITIONS.stage(),
                    SourceRef.of("SRC", SourceType.ACQUISITIONS.name(), provider, row.externalAcquisitionId(),
                            importFileId, row.lineNo()),
                    existing.amount().value(), amount.value(), IssueRecorder.conflictDetail(differing), provider,
                    parsed.businessDate(), run);
            conflicts++;
        }
        writer.insertAcquisitions(added);
        return new ChunkTally(inserted, duplicates, conflicts);
    }

    /** 청크의 키를 이미 가진 레코드. */
    private Map<String, AcquisitionRecord> existing(String provider, List<AcquisitionRow> rows) {
        Map<String, AcquisitionRecord> found = new HashMap<>();
        SqlBatches.split(rows.stream().map(AcquisitionRow::externalAcquisitionId).toList())
                .forEach(batch -> acquisitions.findByProviderAndExternalAcquisitionIdIn(provider, batch)
                        .forEach(record -> found.put(record.externalAcquisitionId(), record)));
        return found;
    }

    /** 새로 넣을 행(키마다 첫 줄)의 청구 요청 ID. 이미 적재된 행의 청구는 잠그지 않는다. */
    private static List<String> newRequestIds(List<AcquisitionRow> rows, Map<String, AcquisitionRecord> known) {
        Map<String, String> requestIds = new HashMap<>();
        rows.stream()
                .filter(row -> !known.containsKey(row.externalAcquisitionId()))
                .forEach(row -> requestIds.putIfAbsent(row.externalAcquisitionId(), row.requestId()));
        return List.copyOf(requestIds.values());
    }
}
