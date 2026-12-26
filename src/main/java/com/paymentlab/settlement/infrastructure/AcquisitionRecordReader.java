package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionKind;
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
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 매입 결과를 값으로 묶어 읽는다. 모두 LOADED 파일의 행만이고 키 하나 안에서 레코드 ID 순이다(4a 설계 5.5). */
@Repository
public class AcquisitionRecordReader {

    public record Row(long id, String provider, String externalAcquisitionId, String requestId, AcquisitionKind kind,
            Money amount, String status, LocalDate businessDate, boolean precededSubmission, String originalExtTxId,
            String payoutGroupId) {
    }

    /** %s는 r의 인덱스 힌트다. 인덱스와 조인 순서를 정하는 까닭은 {@link SqlBatches}를 본다. */
    private static final String SELECT = """
            SELECT STRAIGHT_JOIN r.id, r.provider, r.external_acquisition_id, r.request_id, r.kind, r.amount, r.status,
                   r.business_date, r.preceded_submission, r.original_ext_tx_id, r.payout_group_id
            FROM acquisition_record r %s
            JOIN import_file f ON f.id = r.import_file_id
            WHERE f.status = 'LOADED'
            """;

    private final JdbcTemplate jdbcTemplate;

    public AcquisitionRecordReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 요청 ID → 결과. 종류로 거르지 않는다. 거르면 종류가 다른 결과가 없는 것으로 보인다. */
    public Map<String, List<Row>> loadedByRequestIds(String provider, Collection<String> requestIds) {
        Map<String, List<Row>> found = new LinkedHashMap<>();
        for (List<String> batch : SqlBatches.split(new LinkedHashSet<>(requestIds))) {
            query("FORCE INDEX (idx_acquisition_record_request)",
                    "AND r.provider = ? AND r.request_id IN (" + SqlBatches.placeholders(batch.size()) + ")",
                    provider, batch)
                    .forEach(row -> found.computeIfAbsent(row.requestId(), id -> new ArrayList<>()).add(row));
        }
        return found;
    }

    /** 그 지급 그룹을 가리키는 ACQUIRED 결과. */
    public List<Row> loadedAcquiredOfGroup(String provider, String payoutGroupId) {
        return jdbcTemplate.query(SELECT.formatted("")
                + "AND r.provider = ? AND r.payout_group_id = ? AND r.status = 'ACQUIRED'"
                + " ORDER BY r.id", AcquisitionRecordReader::map, provider, payoutGroupId);
    }

    public Map<Long, Row> loadedByIds(Collection<Long> ids) {
        Map<Long, Row> found = new LinkedHashMap<>();
        for (List<Long> batch : SqlBatches.split(new LinkedHashSet<>(ids))) {
            put(found, Row::id, jdbcTemplate.query(
                    SELECT.formatted("FORCE INDEX (PRIMARY)") + "AND r.id IN (" + SqlBatches.placeholders(batch.size()) + ") ORDER BY r.id",
                    AcquisitionRecordReader::map, batch.toArray()));
        }
        return found;
    }

    /** 외부 매입 ID → 결과. */
    public Map<String, Row> loadedByExternalIds(String provider, Collection<String> externalAcquisitionIds) {
        Map<String, Row> found = new LinkedHashMap<>();
        for (List<String> batch : SqlBatches.split(new LinkedHashSet<>(externalAcquisitionIds))) {
            put(found, Row::externalAcquisitionId, query("FORCE INDEX (uk_acquisition_record)",
                    "AND r.provider = ? AND r.external_acquisition_id IN (" + SqlBatches.placeholders(batch.size())
                            + ")", provider, batch));
        }
        return found;
    }

    private List<Row> query(String index, String condition, String provider, List<String> keys) {
        List<Object> args = new ArrayList<>(keys.size() + 1);
        args.add(provider);
        args.addAll(keys);
        return jdbcTemplate.query(SELECT.formatted(index) + condition + " ORDER BY r.id", AcquisitionRecordReader::map,
                args.toArray());
    }

    private static <K> void put(Map<K, Row> found, Function<Row, K> keyOf, List<Row> rows) {
        rows.forEach(row -> found.put(keyOf.apply(row), row));
    }

    private static Row map(ResultSet rs, int rowNum) throws SQLException {
        return new Row(rs.getLong("id"), rs.getString("provider"), rs.getString("external_acquisition_id"),
                rs.getString("request_id"), AcquisitionKind.valueOf(rs.getString("kind")),
                Money.won(rs.getLong("amount")), rs.getString("status"),
                rs.getObject("business_date", LocalDate.class), rs.getBoolean("preceded_submission"),
                rs.getString("original_ext_tx_id"), rs.getString("payout_group_id"));
    }
}
