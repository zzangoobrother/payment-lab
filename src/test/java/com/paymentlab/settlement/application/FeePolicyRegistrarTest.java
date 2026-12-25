package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.settlement.application.FeePolicyRegistrar.Registered;
import com.paymentlab.settlement.application.FeePolicyRegistrar.Registration;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.FeePolicyReader.VersionRow;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 수수료 정책 버전 등록(4c 설계 5.5 "등록"). */
class FeePolicyRegistrarTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    FeePolicyRegistrar registrar;
    @Autowired
    FeePolicyReader reader;

    private static Registration registration(String version, LocalDate effectiveFrom, String rate, String reason) {
        return new Registration(version, effectiveFrom,
                Map.of("A", new BigDecimal(rate), "B", new BigDecimal(rate)), reason);
    }

    private VersionRow row(String version) {
        return reader.all().stream().filter(row -> row.version().equals(version)).findFirst().orElseThrow();
    }

    /** 버전 행과 요율 행의 수. */
    private List<Long> rowCounts() {
        return List.of(
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_policy_version", Long.class),
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_fee_rule", Long.class));
    }

    @Test
    void registersVersionWithRatesOperatorAndReason() {
        Registered registered = registrar.register(registration("2", DAY, "0.02", "요율 인상"), "op-kim");

        assertThat(registered.created()).isTrue();
        assertThat(registered.seq()).isGreaterThan(row("1").seq());
        VersionRow row = row("2");
        assertThat(row.seq()).isEqualTo(registered.seq());
        assertThat(row.effectiveFrom()).isEqualTo(DAY);
        assertThat(row.rates()).containsOnlyKeys("A", "B").allSatisfy(
                (provider, rate) -> assertThat(rate).isEqualByComparingTo("0.02"));
        assertThat(row.registeredBy()).isEqualTo("op-kim");
        assertThat(row.reason()).isEqualTo("요율 인상");
        assertThat(row.createdAt()).isEqualTo(TestTime.BASE_TIME);
        assertThat(row.reconciledAt()).isNull();
        assertThat(reader.unreconciled()).containsExactly(new FeePolicyReader.PendingVersion("2", DAY));
    }

    @Test
    void sameContentReplayReturnsExistingWithoutChange() {
        Registered first = registrar.register(registration("2", DAY, "0.02", "처음"), "op-kim");
        VersionRow before = row("2");
        List<Long> counts = rowCounts();

        Registered replay = registrar.register(registration("2", DAY, "0.02", "다른 사유"), "op-lee");

        assertThat(replay).isEqualTo(new Registered(first.seq(), false));
        assertThat(rowCounts()).isEqualTo(counts);
        assertThat(row("2")).isEqualTo(before);
    }

    @Test
    void differentRateOrEffectiveDateConflicts() {
        registrar.register(registration("2", DAY, "0.02", "처음"), "op-kim");
        VersionRow before = row("2");
        List<Long> counts = rowCounts();

        assertThatThrownBy(() -> registrar.register(registration("2", DAY, "0.021", "요율"), "op-kim"))
                .isInstanceOf(FeePolicyVersionConflictException.class);
        assertThatThrownBy(() -> registrar.register(registration("2", DAY.plusDays(1), "0.02", "시작일"), "op-kim"))
                .isInstanceOf(FeePolicyVersionConflictException.class);
        // 결제사 집합이 달라도 다른 내용이다
        assertThatThrownBy(() -> registrar.register(
                new Registration("2", DAY, Map.of("A", new BigDecimal("0.02")), "결제사"), "op-kim"))
                .isInstanceOf(FeePolicyVersionConflictException.class);

        assertThat(rowCounts()).isEqualTo(counts);
        assertThat(row("2")).isEqualTo(before);
    }

    @Test
    void rateEqualByValueIsSameContent() {
        registrar.register(registration("2", DAY, "0.02", "처음"), "op-kim");

        assertThat(registrar.register(registration("2", DAY, "0.020000", "재전송"), "op-kim").created()).isFalse();
    }

    @Test
    void versionDifferingOnlyInCaseIsANewVersion() {
        Registered lower = registrar.register(registration("v2", DAY, "0.02", "소문자"), "op-kim");

        Registered upper = registrar.register(registration("V2", DAY, "0.03", "대문자"), "op-kim");

        assertThat(upper.created()).isTrue();
        assertThat(upper.seq()).isGreaterThan(lower.seq());
        assertThat(row("v2").rates().get("A")).isEqualByComparingTo("0.02");
        assertThat(row("V2").rates().get("A")).isEqualByComparingTo("0.03");
    }
}
