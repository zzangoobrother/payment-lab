package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.shared.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 카드 원장(attempt_id가 있는 payment_entry)을 결제 테이블에서 잠금 없이 읽기만 한다.
 * 포인트 원장은 시도가 없어 조인에서 빠진다.
 */
@Repository
public class CardLedgerReader {

    /** SELECT 뒤의 컬럼과 조인. 앞에 "SELECT "나 옵티마이저 힌트를 붙인다. */
    private static final String LEDGER = """
            e.id, e.leg_id, l.payment_id, e.action, e.amount, a.provider, a.ext_tx_id,
                   auth_attempt.ext_tx_id AS authorization_ext_tx_id, e.created_at,
                   a.created_at AS attempt_created_at
            FROM payment_entry e
            JOIN payment_attempt a ON a.id = e.attempt_id
            JOIN payment_leg l ON l.id = e.leg_id
            LEFT JOIN payment_entry auth ON auth.leg_id = e.leg_id AND auth.action = 'AUTHORIZE'
                AND auth.cancel_key = 0
            LEFT JOIN payment_attempt auth_attempt ON auth_attempt.id = auth.attempt_id
            """;

    /** 원장 ID 묶음 조회의 SELECT. 인덱스와 조인 순서를 정하는 까닭은 {@link SqlBatches}를 본다. */
    private static final String SELECT_BY_IDS = "SELECT /*+ JOIN_FIXED_ORDER() INDEX(e PRIMARY) INDEX(a PRIMARY)"
            + " INDEX(l PRIMARY) INDEX(auth uk_payment_entry_leg_action_cancel) INDEX(auth_attempt PRIMARY) */ ";

    private final JdbcTemplate jdbcTemplate;

    public CardLedgerReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 청구 행이 없는 카드 원장. 승인 원장을 먼저, 그 안에서는 ID 순이다.
     * payment_attempt.provider는 대소문자를 무시하므로 바이트 일치 조건을 더한다(앞의 조건은 인덱스용이다).
     */
    public List<CardEntry> findWithoutRequest(String provider, Instant createdBefore) {
        return jdbcTemplate.query("SELECT " + LEDGER + """
                WHERE a.provider = ? AND a.provider COLLATE utf8mb4_0900_bin = ? AND e.created_at < ?
                  AND NOT EXISTS (SELECT 1 FROM acquisition_request r WHERE r.payment_entry_id = e.id)
                ORDER BY CASE e.action WHEN 'AUTHORIZE' THEN 0 ELSE 1 END, e.id""",
                CardLedgerReader::map, provider, provider, LocalDateTime.ofInstant(createdBefore, ZoneOffset.UTC));
    }

    public boolean isFullyCanceled(long legId) {
        return findFullCancels(List.of(legId)).containsKey(legId);
    }

    /**
     * 전액 취소된 Leg의 ID → 마지막 카드 취소 원장 ID. 전액 취소는 {@code CANCEL} 원장의 합이
     * {@code AUTHORIZE} 원장 금액과 같은 것이다. 부분 취소만 된 Leg와 취소가 없는 Leg는 빠진다.
     */
    public Map<Long, Long> findFullCancels(Collection<Long> legIds) {
        Map<Long, Long> cancelEntryIds = new LinkedHashMap<>();
        for (List<Long> batch : SqlBatches.split(new LinkedHashSet<>(legIds))) {
            jdbcTemplate.query("SELECT leg_id, MAX(CASE WHEN action = 'CANCEL' THEN id END) AS cancel_entry_id"
                            + " FROM payment_entry FORCE INDEX (uk_payment_entry_leg_action_cancel)"
                            + " WHERE leg_id IN (" + SqlBatches.placeholders(batch.size()) + ")"
                            + " AND attempt_id IS NOT NULL GROUP BY leg_id"
                            + " HAVING SUM(CASE WHEN action = 'CANCEL' THEN amount ELSE 0 END)"
                            + " = SUM(CASE WHEN action = 'AUTHORIZE' THEN amount ELSE 0 END)",
                    rs -> {
                        cancelEntryIds.put(rs.getLong("leg_id"), rs.getLong("cancel_entry_id"));
                    }, batch.toArray());
        }
        return cancelEntryIds;
    }

    /** Leg ID → 카드 승인 원장 ID. 없는 Leg는 빠진다. */
    public Map<Long, Long> findAuthorizationEntryIds(Collection<Long> legIds) {
        return findEntryIds(legIds, "AUTHORIZE");
    }

    public Optional<CardEntry> findEntry(long entryId) {
        return Optional.ofNullable(findEntries(List.of(entryId)).get(entryId));
    }

    /** 원장 ID → 카드 원장. 없는 원장은 빠진다. */
    public Map<Long, CardEntry> findEntries(Collection<Long> entryIds) {
        Map<Long, CardEntry> entries = new LinkedHashMap<>();
        for (List<Long> batch : SqlBatches.split(new LinkedHashSet<>(entryIds))) {
            jdbcTemplate.query(SELECT_BY_IDS + LEDGER + "WHERE e.id IN (" + SqlBatches.placeholders(batch.size()) + ")",
                            CardLedgerReader::map, batch.toArray())
                    .forEach(entry -> entries.put(entry.entryId(), entry));
        }
        return entries;
    }

    private Map<Long, Long> findEntryIds(Collection<Long> legIds, String action) {
        Map<Long, Long> entryIds = new LinkedHashMap<>();
        for (List<Long> batch : SqlBatches.split(new LinkedHashSet<>(legIds))) {
            List<Object> args = new ArrayList<>(batch);
            args.add(action);
            jdbcTemplate.query("SELECT leg_id, id FROM payment_entry FORCE INDEX (uk_payment_entry_leg_action_cancel)"
                            + " WHERE leg_id IN ("
                            + SqlBatches.placeholders(batch.size()) + ") AND action = ? AND attempt_id IS NOT NULL",
                    rs -> {
                        entryIds.put(rs.getLong("leg_id"), rs.getLong("id"));
                    }, args.toArray());
        }
        return entryIds;
    }

    private static CardEntry map(ResultSet rs, int rowNum) throws SQLException {
        return new CardEntry(rs.getLong("id"), rs.getLong("leg_id"), rs.getLong("payment_id"),
                rs.getString("action"), Money.won(rs.getLong("amount")), rs.getString("provider"),
                rs.getString("ext_tx_id"), rs.getString("authorization_ext_tx_id"), instant(rs, "created_at"),
                instant(rs, "attempt_created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}
