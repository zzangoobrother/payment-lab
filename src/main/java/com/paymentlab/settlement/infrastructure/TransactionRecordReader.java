package com.paymentlab.settlement.infrastructure;

import com.paymentlab.shared.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 결제사 거래 내역을 값으로 묶어 읽는다. LOADED 파일의 행만이고 키 하나 안에서 레코드 ID 순이다(4a 설계 5.5). */
@Repository
public class TransactionRecordReader {

    public record Row(long id, String provider, String kind, String extTxId, String merchantRequestId,
            String originalExtTxId, Money amount, LocalDate businessDate) {
    }

    private final JdbcTemplate jdbcTemplate;

    public TransactionRecordReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 요청 ID(merchant_request_id) → 거래 내역 행. */
    public Map<String, List<Row>> loadedByRequestIds(String provider, String kind, Collection<String> requestIds) {
        Map<String, List<Row>> found = new LinkedHashMap<>();
        for (List<String> batch : SqlBatches.split(new LinkedHashSet<>(requestIds))) {
            List<Object> args = new ArrayList<>(batch.size() + 2);
            args.add(provider);
            args.add(kind);
            args.addAll(batch);
            // 인덱스와 조인 순서를 정하는 까닭은 SqlBatches를 본다
            jdbcTemplate.query("""
                    SELECT STRAIGHT_JOIN r.id, r.provider, r.kind, r.ext_tx_id, r.merchant_request_id, r.original_ext_tx_id,
                           r.amount, r.business_date
                    FROM provider_transaction_record r FORCE INDEX (idx_provider_transaction_request)
                    JOIN import_file f ON f.id = r.import_file_id
                    WHERE f.status = 'LOADED' AND r.provider = ? AND r.kind = ?
                      AND r.merchant_request_id IN (%s)
                    ORDER BY r.id""".formatted(SqlBatches.placeholders(batch.size())),
                    TransactionRecordReader::map, args.toArray())
                    .forEach(row -> found.computeIfAbsent(row.merchantRequestId(), id -> new ArrayList<>())
                            .add(row));
        }
        return found;
    }

    private static Row map(ResultSet rs, int rowNum) throws SQLException {
        return new Row(rs.getLong("id"), rs.getString("provider"), rs.getString("kind"), rs.getString("ext_tx_id"),
                rs.getString("merchant_request_id"), rs.getString("original_ext_tx_id"),
                Money.won(rs.getLong("amount")), rs.getObject("business_date", LocalDate.class));
    }
}
