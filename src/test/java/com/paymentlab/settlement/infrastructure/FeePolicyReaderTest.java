package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.support.IntegrationTest;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 활성 정책 버전과 결제사별 수수료율 읽기(설계 5.5). */
class FeePolicyReaderTest extends IntegrationTest {

    private static final BigDecimal SEED_RATE = new BigDecimal("0.015000");

    @Autowired
    FeePolicyReader reader;

    /** 기반 클래스의 정리 목록은 정책 테이블을 지우지 않으므로 여기서 시드로 되돌린다. */
    @AfterEach
    void restoreSeedPolicy() {
        jdbcTemplate.update("UPDATE settlement_policy_version SET active = TRUE WHERE version = '1'");
        jdbcTemplate.update("""
                INSERT IGNORE INTO settlement_fee_rule (version, provider, fee_rate)
                VALUES ('1', 'A', 0.015000), ('1', 'B', 0.015000)""");
    }

    @Test
    void readsSeededActiveVersion() {
        FeePolicy policy = reader.active();

        assertThat(policy.version()).isEqualTo("1");
        assertThat(policy.rateOf("A")).contains(SEED_RATE);
        assertThat(policy.rateOf("B")).contains(SEED_RATE);
        // 결제사 이름은 바이트로 구분한다
        assertThat(policy.rateOf("a")).isEmpty();
    }

    @Test
    void missingProviderHasNoRate() {
        jdbcTemplate.update("DELETE FROM settlement_fee_rule WHERE version = '1' AND provider = 'B'");

        FeePolicy policy = reader.active();

        assertThat(policy.version()).isEqualTo("1");
        assertThat(policy.rateOf("A")).contains(SEED_RATE);
        assertThat(policy.rateOf("B")).isEmpty();
    }

    @Test
    void noActiveVersionMeansNoRuleForEveryProvider() {
        jdbcTemplate.update("UPDATE settlement_policy_version SET active = FALSE");

        FeePolicy policy = reader.active();

        assertThat(policy).isEqualTo(FeePolicy.none());
        assertThat(policy.version()).isNull();
        assertThat(policy.rateOf("A")).isEmpty();
        assertThat(policy.rateOf("B")).isEmpty();
    }
}
