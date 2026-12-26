package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.ParsedSourceFile.TransactionRow;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.ProviderTransactionRecordRepository;
import com.paymentlab.settlement.infrastructure.SourceRecordWriter;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import com.paymentlab.shared.money.Money;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 거래 내역 청크 하나를 적재한다(5c 설계 5.7). 기존 레코드는 유일 키로 한 번에 읽고 새 행은 끝에 한 번에 넣는다.
 * 판정은 줄 순서대로 하며, 같은 청크의 앞 줄은 기존 레코드로 본다.
 */
@Component
class TransactionChunkLoader {

    /** 결제사 안의 유일 키. */
    private record Key(String kind, String extTxId) {
    }

    private final ProviderTransactionRecordRepository transactions;
    private final SourceRecordWriter writer;
    private final IssueRecorder issueRecorder;

    TransactionChunkLoader(ProviderTransactionRecordRepository transactions, SourceRecordWriter writer,
            IssueRecorder issueRecorder) {
        this.transactions = transactions;
        this.writer = writer;
        this.issueRecorder = issueRecorder;
    }

    /** 호출자의 청크 트랜잭션 안에서만 부른다. 실행 소유는 호출자가 이미 확인했다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChunkTally load(ParsedSourceFile parsed, List<TransactionRow> rows, long importFileId, RunContext run) {
        String provider = parsed.source();
        Map<Key, ProviderTransactionRecord> known = existing(provider, rows);
        List<ProviderTransactionRecord> added = new ArrayList<>();
        int inserted = 0;
        int duplicates = 0;
        int conflicts = 0;
        for (TransactionRow row : rows) {
            Key key = new Key(row.kind(), row.extTxId());
            Money amount = Money.won(row.amount());
            ProviderTransactionRecord existing = known.get(key);
            if (existing == null) {
                ProviderTransactionRecord record = new ProviderTransactionRecord(provider, row.kind(),
                        row.extTxId(), row.merchantRequestId(), row.originalExtTxId(), amount, row.occurredAt(),
                        parsed.businessDate(), importFileId, row.lineNo());
                known.put(key, record);
                added.add(record);
                inserted++;
                continue;
            }
            // 이 파일이 끊기기 전에 넣은 행이다
            if (existing.isFrom(importFileId, row.lineNo())) {
                inserted++;
                continue;
            }
            List<String> differing = existing.differingFields(row.merchantRequestId(), row.originalExtTxId(),
                    row.occurredAt(), parsed.businessDate());
            if (differing.isEmpty() && existing.amount().equals(amount)) {
                duplicates++;
                continue;
            }
            issueRecorder.recordConflict(SourceType.TRANSACTIONS.stage(),
                    SourceRef.of("SRC", SourceType.TRANSACTIONS.name(), provider, row.kind(), row.extTxId(),
                            importFileId, row.lineNo()),
                    existing.amount().value(), amount.value(), IssueRecorder.conflictDetail(differing), provider,
                    parsed.businessDate(), run);
            conflicts++;
        }
        writer.insertTransactions(added);
        return new ChunkTally(inserted, duplicates, conflicts);
    }

    /** 청크의 키를 이미 가진 레코드. */
    private Map<Key, ProviderTransactionRecord> existing(String provider, List<TransactionRow> rows) {
        Map<String, List<String>> extTxIds = rows.stream().collect(Collectors.groupingBy(TransactionRow::kind,
                LinkedHashMap::new, Collectors.mapping(TransactionRow::extTxId, Collectors.toList())));
        Map<Key, ProviderTransactionRecord> found = new HashMap<>();
        extTxIds.forEach((kind, ids) -> SqlBatches.split(ids).forEach(batch -> transactions
                .findByProviderAndKindAndExtTxIdIn(provider, kind, batch)
                .forEach(record -> found.put(new Key(record.kind(), record.extTxId()), record))));
        return found;
    }
}
