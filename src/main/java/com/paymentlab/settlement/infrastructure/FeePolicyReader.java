package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.FeePolicy;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 활성 수수료 정책을 읽는다. */
@Repository
public class FeePolicyReader {

    private final JdbcTemplate jdbcTemplate;

    public FeePolicyReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 활성 버전과 그 요율들. 활성 버전이 없으면 {@link FeePolicy#none()}이다. */
    public FeePolicy active() {
        return jdbcTemplate.query("""
                SELECT v.version, r.provider, r.fee_rate
                FROM settlement_policy_version v
                LEFT JOIN settlement_fee_rule r ON r.version = v.version
                WHERE v.active = TRUE""", rs -> {
            String version = null;
            Map<String, BigDecimal> rates = new HashMap<>();
            while (rs.next()) {
                version = rs.getString("version");
                String provider = rs.getString("provider");
                // 요율 행이 하나도 없는 버전은 provider가 NULL인 한 행으로 온다
                if (provider != null) {
                    rates.put(provider, rs.getBigDecimal("fee_rate"));
                }
            }
            return new FeePolicy(version, rates);
        });
    }
}
