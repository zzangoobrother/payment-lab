package com.paymentlab.settlement.application;

import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.FeePolicyReader.VersionRow;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 수수료 정책 버전의 등록과 대사 반영 표시(설계 5.5). 등록한 버전과 요율은 바꾸거나 지우지 않는다. 뒤에 바뀌는 것은
 * 대사 반영 시각뿐이다.
 */
@Component
public class FeePolicyRegistrar {

    private final JobStartLock jobStartLock;
    private final FeePolicyReader feePolicies;
    private final JdbcTemplate jdbcTemplate;

    public FeePolicyRegistrar(JobStartLock jobStartLock, FeePolicyReader feePolicies, JdbcTemplate jdbcTemplate) {
        this.jobStartLock = jobStartLock;
        this.feePolicies = feePolicies;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** @param rates 결제사 → 요율 */
    public record Registration(String version, LocalDate effectiveFrom, Map<String, BigDecimal> rates,
            String reason) {
    }

    /**
     * @param seq     등록 순서
     * @param created 이번에 만들었으면 true. 같은 내용의 재전송이면 false
     */
    public record Registered(long seq, boolean created) {
    }

    /**
     * 작업 시작 잠금 뒤의 읽기가 앞선 등록의 커밋을 보도록 READ_COMMITTED로 돈다. 실행자와 사유는 내용 비교에 넣지
     * 않는다.
     *
     * @throws FeePolicyVersionConflictException 같은 버전이 다른 적용 시작일이나 요율로 있을 때
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Registered register(Registration registration, String operatorId) {
        Instant now = jobStartLock.acquire();
        Optional<VersionRow> existing = find(registration.version());
        if (existing.isPresent()) {
            if (!sameContent(existing.get(), registration)) {
                throw new FeePolicyVersionConflictException(registration.version());
            }
            return new Registered(existing.get().seq(), false);
        }
        jdbcTemplate.update("INSERT INTO settlement_policy_version (version, created_at, effective_from,"
                + " registered_by, reason) VALUES (?, ?, ?, ?, ?)", registration.version(), utc(now),
                registration.effectiveFrom(), operatorId, registration.reason());
        registration.rates().forEach((provider, rate) -> jdbcTemplate.update(
                "INSERT INTO settlement_fee_rule (version, provider, fee_rate) VALUES (?, ?, ?)",
                registration.version(), provider, rate));
        return new Registered(find(registration.version()).orElseThrow().seq(), true);
    }

    /** 대사가 수집 때 본 버전을 반영했다고 표시한다. 이미 표시된 행은 그대로 둔다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void markReconciled(Collection<String> versions, Instant now) {
        versions.forEach(version -> jdbcTemplate.update(
                "UPDATE settlement_policy_version SET reconciled_at = ? WHERE version = ? AND reconciled_at IS NULL",
                utc(now), version));
    }

    /** 버전 이름은 대소문자까지 같아야 한다. */
    private Optional<VersionRow> find(String version) {
        return feePolicies.all().stream().filter(row -> row.version().equals(version)).findFirst();
    }

    private static boolean sameContent(VersionRow row, Registration registration) {
        Map<String, BigDecimal> rates = registration.rates();
        return row.effectiveFrom().equals(registration.effectiveFrom())
                && row.rates().keySet().equals(rates.keySet())
                && rates.entrySet().stream()
                        .allMatch(rate -> row.rates().get(rate.getKey()).compareTo(rate.getValue()) == 0);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
