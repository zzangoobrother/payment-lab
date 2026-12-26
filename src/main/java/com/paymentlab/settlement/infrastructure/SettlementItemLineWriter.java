package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.SettlementItemLine;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마감 행을 여러 행 INSERT로 넣는다(5c 설계 5.5). 구성 거래마다 있는 행이라 엔티티로 만들지 않는다. ID는 받은 순서대로
 * 늘어난다. 항목의 삽입, 대상의 처리 표시와 함께 커밋돼야 하므로 호출자의 트랜잭션 안에서만 부른다.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class SettlementItemLineWriter {

    private static final List<String> COLUMNS = List.of("item_id", "external_acquisition_id", "request_id", "kind",
            "result_amount", "request_amount", "payment_entry_id", "payment_id", "counted", "exclusion",
            "acquisition_record_id");

    private final JdbcTemplate jdbcTemplate;

    public SettlementItemLineWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insertAll(long itemId, List<SettlementItemLine.Values> lines) {
        SqlBatches.insert(jdbcTemplate, "settlement_item_line", COLUMNS, lines.stream()
                .map(line -> new Object[] {itemId, line.externalAcquisitionId(), line.requestId(), line.kind(),
                        line.resultAmount(), line.requestAmount(), line.paymentEntryId(), line.paymentId(),
                        line.counted(), line.exclusion(), line.acquisitionRecordId()})
                .toList());
    }
}
