package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 영업일에 적용할 정책 버전과 결제사별 수수료율 읽기(4c 설계 5.5). */
class FeePolicyReaderTest extends IntegrationTest {

    private static final BigDecimal SEED_RATE = new BigDecimal("0.015000");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    FeePolicyReader reader;

    @Test
    void seedAppliesToEveryDate() {
        LocalDate today = LocalDate.ofInstant(testTime.now(), ZoneOffset.UTC);
        for (LocalDate date : new LocalDate[] {LocalDate.of(1970, 1, 1), today}) {
            FeePolicy policy = reader.applicableOn(date);

            assertThat(policy.version()).isEqualTo("1");
            assertThat(policy.rateOf("A")).contains(SEED_RATE);
            assertThat(policy.rateOf("B")).contains(SEED_RATE);
            // 결제사 이름은 바이트로 구분한다
            assertThat(policy.rateOf("a")).isEmpty();
        }
    }

    @Test
    void versionAppliesFromItsEffectiveDate() {
        feePolicies.register("2", DAY, Map.of("A", "0.020000"));
        feePolicies.register("3", DAY.plusDays(5), Map.of("A", "0.030000"));

        assertThat(reader.applicableOn(DAY.minusDays(1)).version()).isEqualTo("1");
        assertThat(reader.applicableOn(DAY).version()).isEqualTo("2");
        assertThat(reader.applicableOn(DAY.plusDays(4)).version()).isEqualTo("2");
        assertThat(reader.applicableOn(DAY.plusDays(5)).version()).isEqualTo("3");
        assertThat(reader.applicableOn(DAY).rateOf("A")).contains(new BigDecimal("0.020000"));
    }

    @Test
    void laterRegistrationWinsOnSameEffectiveDate() {
        // 버전 문자열 순서와 등록 순서를 거꾸로 둔다
        feePolicies.register("z", DAY, Map.of("A", "0.020000"));
        feePolicies.register("b", DAY, Map.of("A", "0.030000"));

        FeePolicy policy = reader.applicableOn(DAY);

        assertThat(policy.version()).isEqualTo("b");
        assertThat(policy.ratesByProvider()).containsOnly(Map.entry("A", new BigDecimal("0.030000")));
    }

    @Test
    void dateBeforeEveryVersionHasNoPolicy() {
        jdbcTemplate.update("UPDATE settlement_policy_version SET effective_from = ? WHERE version = '1'", DAY);

        FeePolicy policy = reader.applicableOn(DAY.minusDays(1));

        assertThat(policy).isEqualTo(FeePolicy.none());
        assertThat(policy.version()).isNull();
        assertThat(policy.rateOf("A")).isEmpty();
        assertThat(policy.rateOf("B")).isEmpty();
    }

    @Test
    void missingProviderHasNoRate() {
        jdbcTemplate.update("DELETE FROM settlement_fee_rule WHERE version = '1' AND provider = 'B'");

        FeePolicy policy = reader.applicableOn(DAY);

        assertThat(policy.version()).isEqualTo("1");
        assertThat(policy.rateOf("A")).contains(SEED_RATE);
        assertThat(policy.rateOf("B")).isEmpty();
    }

    @Test
    void byVersionReadsThatVersionRegardlessOfDate() {
        feePolicies.register("future", LocalDate.of(9999, 12, 31), Map.of("A", "0.020000"));
        feePolicies.register("empty", DAY, Map.of());

        assertThat(reader.byVersion("future")).contains(
                new FeePolicy("future", Map.of("A", new BigDecimal("0.020000"))));
        assertThat(reader.byVersion("empty")).contains(new FeePolicy("empty", Map.of()));
        assertThat(reader.byVersion("FUTURE")).isEmpty();
    }
}
