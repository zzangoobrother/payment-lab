package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.FeePolicy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 수수료 정책 버전을 읽는다. */
@Repository
public class FeePolicyReader {

    private final JdbcTemplate jdbcTemplate;

    public FeePolicyReader(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 그 영업일에 적용하는 버전과 요율들. 적용 시작일이 그날 이전인 버전 가운데 시작일이 가장 늦고, 같으면 나중에
     * 등록한 것이다. 그런 버전이 없으면 {@link FeePolicy#none()}이다.
     */
    public FeePolicy applicableOn(LocalDate businessDate) {
        // 버전과 요율을 한 문장으로 읽어 그 사이에 정책이 등록돼도 어긋나지 않게 한다
        return jdbcTemplate.query("""
                SELECT v.version, r.provider, r.fee_rate
                FROM (SELECT version FROM settlement_policy_version WHERE effective_from <= ?
                      ORDER BY effective_from DESC, seq DESC LIMIT 1) v
                LEFT JOIN settlement_fee_rule r ON r.version = v.version""", FeePolicyReader::read, businessDate);
    }

    /** 적용 시작일과 무관하게 그 버전을 읽는다. 버전 이름은 대소문자까지 같아야 한다. */
    public Optional<FeePolicy> byVersion(String version) {
        FeePolicy policy = jdbcTemplate.query("""
                SELECT v.version, r.provider, r.fee_rate
                FROM settlement_policy_version v
                LEFT JOIN settlement_fee_rule r ON r.version = v.version
                WHERE v.version = ?""", FeePolicyReader::read, version);
        return Optional.ofNullable(policy.version() == null ? null : policy);
    }

    private static FeePolicy read(ResultSet rs) throws SQLException {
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
    }
}
