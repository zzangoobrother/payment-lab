package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** 정산 작업이 결제·포인트 데이터를 바꾸지 않았는지 확인하기 위한 전체 행 사본. */
public record LedgerSnapshot(Map<String, List<Map<String, Object>>> tables) {

    /** 테이블과 기본 키 컬럼. */
    private static final Map<String, String> PRIMARY_KEYS = Map.ofEntries(
            Map.entry("payment", "id"),
            Map.entry("payment_leg", "id"),
            Map.entry("payment_attempt", "id"),
            Map.entry("payment_entry", "id"),
            Map.entry("orders", "id"),
            Map.entry("recovery_task", "id"),
            Map.entry("point_account", "member_id"),
            Map.entry("point_lot", "id"),
            Map.entry("point_ledger", "id"),
            Map.entry("point_reservation", "id"),
            Map.entry("point_reservation_lot", "id"));

    public static LedgerSnapshot take(JdbcTemplate jdbcTemplate) {
        Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();
        PRIMARY_KEYS.forEach((table, key) -> tables.put(table,
                jdbcTemplate.queryForList("SELECT * FROM " + table + " ORDER BY " + key)));
        return new LedgerSnapshot(tables);
    }

    public void assertUnchangedSince(LedgerSnapshot before) {
        tables.forEach((table, rows) -> assertThat(rows).as(table).isEqualTo(before.tables().get(table)));
    }
}
