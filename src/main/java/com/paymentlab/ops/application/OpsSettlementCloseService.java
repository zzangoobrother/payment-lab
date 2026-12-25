package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.FeePolicyVersionConflictException;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 영업일 마감 운영 명령과 조회(설계 5.9). 요청 검증은 명령의 트랜잭션을 열기 전에 끝낸다. */
@Service
public class OpsSettlementCloseService {

    /** settlement_policy_version.version 컬럼 길이. */
    private static final int MAX_VERSION_LENGTH = 32;
    /** settlement_fee_rule.fee_rate의 소수 자릿수. */
    private static final int RATE_SCALE = 6;
    /** settlement_adjustment.adjustment_ref 컬럼 길이. */
    private static final int MAX_ADJUSTMENT_REF_LENGTH = 64;

    private final OpsSettlementCloseTransaction transaction;
    private final FeePolicyReader feePolicies;
    private final OpsSettlementService settlementService;
    private final Set<String> settlementProviders;

    public OpsSettlementCloseService(OpsSettlementCloseTransaction transaction, FeePolicyReader feePolicies,
            OpsSettlementService settlementService, Set<String> settlementProviders) {
        this.transaction = transaction;
        this.feePolicies = feePolicies;
        this.settlementService = settlementService;
        this.settlementProviders = settlementProviders;
    }

    /** @param created 이번에 만들었으면 true. 같은 내용의 재전송이면 false */
    public record FeePolicyRegistration(boolean created, FeePolicyView policy) {
    }

    public FeePolicyRegistration registerFeePolicy(String version, String effectiveFrom, List<FeePolicyView.Rate> rates,
            String reason, String operatorId) {
        requireVersion(version);
        LocalDate date = OpsSettlementService.parseDate(effectiveFrom);
        Map<String, BigDecimal> ratesByProvider = requireRates(rates);
        OpsSettlementService.requireReason(reason);
        FeePolicyRegistrar.Registered registered;
        try {
            registered = transaction.registerFeePolicy(
                    new FeePolicyRegistrar.Registration(version, date, ratesByProvider, reason), operatorId);
        } catch (FeePolicyVersionConflictException e) {
            throw new OpsException(OpsErrorCode.FEE_POLICY_VERSION_CONFLICT);
        }
        FeePolicyView view = feePolicies.all().stream()
                .filter(row -> row.seq() == registered.seq())
                .map(OpsSettlementCloseService::toView)
                .findFirst()
                .orElseThrow();
        return new FeePolicyRegistration(registered.created(), view);
    }

    public FeePolicyView.Listing feePolicies() {
        return new FeePolicyView.Listing(feePolicies.all().stream().map(OpsSettlementCloseService::toView).toList());
    }

    /**
     * @param adjustmentRef 관련 조정이 없으면 null
     * @return 종결한 뒤의 이슈
     */
    public SettlementIssueView closeIssue(long issueId, String reason, String adjustmentRef, String operatorId) {
        OpsSettlementService.requireReason(reason);
        if (adjustmentRef != null && (adjustmentRef.isEmpty()
                || adjustmentRef.codePointCount(0, adjustmentRef.length()) > MAX_ADJUSTMENT_REF_LENGTH)) {
            throw invalid();
        }
        transaction.closeIssue(issueId, reason, adjustmentRef, operatorId);
        return settlementService.issue(issueId);
    }

    /** 포기한 회차. */
    public record AbortedClose(long id, LocalDate businessDate, int revision, String status) {
    }

    public AbortedClose abortClose(long settlementRunId, String reason, String operatorId) {
        OpsSettlementService.requireReason(reason);
        SettlementRun run = transaction.abortClose(settlementRunId, reason, operatorId);
        return new AbortedClose(run.id(), run.businessDate(), run.revision(), run.status().name());
    }

    /** 길이는 DB 컬럼처럼 글자(코드 포인트) 수로 잰다. */
    private static void requireVersion(String version) {
        if (version == null || version.isBlank() || version.codePointCount(0, version.length()) > MAX_VERSION_LENGTH) {
            throw invalid();
        }
    }

    /** 자릿수는 적힌 그대로 센다. 0.0150000은 일곱 자리이고 1e-2는 두 자리다. */
    private Map<String, BigDecimal> requireRates(List<FeePolicyView.Rate> rates) {
        if (rates == null || rates.isEmpty()) {
            throw invalid();
        }
        Map<String, BigDecimal> byProvider = new LinkedHashMap<>();
        for (FeePolicyView.Rate rate : rates) {
            if (rate == null || rate.provider() == null || !settlementProviders.contains(rate.provider())) {
                throw invalid();
            }
            BigDecimal feeRate = rate.feeRate();
            if (feeRate == null || feeRate.signum() < 0 || feeRate.compareTo(BigDecimal.ONE) >= 0
                    || feeRate.scale() > RATE_SCALE
                    || byProvider.put(rate.provider(), feeRate.setScale(RATE_SCALE)) != null) {
                throw invalid();
            }
        }
        return byProvider;
    }

    private static FeePolicyView toView(FeePolicyReader.VersionRow row) {
        return new FeePolicyView(row.version(), row.effectiveFrom(), row.seq(),
                row.rates().entrySet().stream()
                        .map(rate -> new FeePolicyView.Rate(rate.getKey(), rate.getValue()))
                        .toList(),
                row.registeredBy(), row.reason(), row.createdAt(), row.reconciledAt());
    }

    private static OpsException invalid() {
        return new OpsException(OpsErrorCode.INVALID_REQUEST);
    }
}
