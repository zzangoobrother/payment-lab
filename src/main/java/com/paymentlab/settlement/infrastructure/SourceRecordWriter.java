package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 원천 레코드를 여러 행 INSERT로 넣는다(5c 설계 5.7). ID는 받은 순서대로 늘어난다. 시각은 JPA 매핑처럼 UTC로 저장한다.
 * 파일의 건수와 함께 커밋돼야 하므로 호출자의 트랜잭션 안에서만 부른다.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class SourceRecordWriter {

    private static final List<String> TRANSACTION_COLUMNS = List.of("provider", "kind", "ext_tx_id",
            "merchant_request_id", "original_ext_tx_id", "amount", "occurred_at", "business_date",
            "import_file_id", "line_no");

    private static final List<String> ACQUISITION_COLUMNS = List.of("provider", "external_acquisition_id",
            "request_id", "kind", "amount", "status", "reject_code", "acquired_at", "business_date",
            "preceded_submission", "original_ext_tx_id", "payout_group_id", "import_file_id", "line_no");

    private final JdbcTemplate jdbcTemplate;

    public SourceRecordWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insertTransactions(List<ProviderTransactionRecord> records) {
        SqlBatches.insert(jdbcTemplate, "provider_transaction_record", TRANSACTION_COLUMNS, records.stream()
                .map(record -> new Object[] {record.provider(), record.kind(), record.extTxId(),
                        record.merchantRequestId(), record.originalExtTxId(), record.amount().value(),
                        utc(record.occurredAt()), record.businessDate(), record.importFileId(), record.lineNo()})
                .toList());
    }

    public void insertAcquisitions(List<AcquisitionRecord> records) {
        SqlBatches.insert(jdbcTemplate, "acquisition_record", ACQUISITION_COLUMNS, records.stream()
                .map(record -> new Object[] {record.provider(), record.externalAcquisitionId(), record.requestId(),
                        record.kind().name(), record.amount().value(), record.status(), record.rejectCode(),
                        utc(record.acquiredAt()), record.businessDate(), record.precededSubmission(),
                        record.originalExtTxId(), record.payoutGroupId(), record.importFileId(), record.lineNo()})
                .toList());
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
