package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.shared.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 매입 청구를 값으로 묶어 읽는다. 엔티티를 세션에 남기지 않고, 앞의 JPA 변경을 flush하지도 않는다. */
@Repository
public class AcquisitionRequestReader {

    public record Row(long id, String requestId, long paymentEntryId, AcquisitionKind kind, String provider,
            Money amount, AcquisitionRequestStatus status, String rejectCode, int submitCount) {
    }

    private static final String SELECT = """
            SELECT id, request_id, payment_entry_id, kind, provider, amount, status, reject_code, submit_count
            FROM acquisition_request
            """;

    private final JdbcTemplate jdbcTemplate;

    public AcquisitionRequestReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 원장 ID → 청구. 청구가 없는 원장은 빠진다. */
    public Map<Long, Row> byEntryIds(Collection<Long> entryIds) {
        return read("payment_entry_id", "uk_acquisition_request_entry", entryIds, Row::paymentEntryId);
    }

    /** 요청 ID → 청구. 결제사가 같은지는 부르는 쪽이 확인한다. */
    public Map<String, Row> byRequestIds(Collection<String> requestIds) {
        return read("request_id", "uk_acquisition_request_request_id", requestIds, Row::requestId);
    }

    /**
     * 이 결제사의 청구를 잠그고 요청 ID → 전송 횟수를 준다. 그런 청구가 없는 요청 ID는 빠진다. 잠금이 남아야 하므로
     * 호출자의 트랜잭션 안에서 부른다. 인덱스를 정하지 않으면 청구가 적을 때 전체를 훑어 다른 청구까지 잠그므로
     * 요청 ID의 유일 인덱스를 지정한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> lockSubmitCounts(String provider, Collection<String> requestIds) {
        Map<String, Integer> counts = new HashMap<>();
        for (List<String> batch : SqlBatches.split(new LinkedHashSet<>(requestIds))) {
            List<Object> args = new ArrayList<>(batch.size() + 1);
            args.add(provider);
            args.addAll(batch);
            jdbcTemplate.query("SELECT request_id, submit_count FROM acquisition_request"
                            + " FORCE INDEX (uk_acquisition_request_request_id)"
                            + " WHERE provider = ? AND request_id IN (" + SqlBatches.placeholders(batch.size())
                            + ") FOR UPDATE",
                    rs -> {
                        counts.put(rs.getString("request_id"), rs.getInt("submit_count"));
                    }, args.toArray());
        }
        return counts;
    }

    /** 인덱스를 정하는 까닭은 {@link SqlBatches}를 본다. */
    private <K> Map<K, Row> read(String column, String index, Collection<K> keys, Function<Row, K> keyOf) {
        Map<K, Row> found = new LinkedHashMap<>();
        for (List<K> batch : SqlBatches.split(new LinkedHashSet<>(keys))) {
            jdbcTemplate.query(SELECT + "FORCE INDEX (" + index + ") WHERE " + column + " IN (" + SqlBatches.placeholders(batch.size()) + ")",
                            AcquisitionRequestReader::map, batch.toArray())
                    .forEach(row -> found.put(keyOf.apply(row), row));
        }
        return found;
    }

    private static Row map(ResultSet rs, int rowNum) throws SQLException {
        return new Row(rs.getLong("id"), rs.getString("request_id"), rs.getLong("payment_entry_id"),
                AcquisitionKind.valueOf(rs.getString("kind")), rs.getString("provider"),
                Money.won(rs.getLong("amount")), AcquisitionRequestStatus.valueOf(rs.getString("status")),
                rs.getString("reject_code"), rs.getInt("submit_count"));
    }
}
