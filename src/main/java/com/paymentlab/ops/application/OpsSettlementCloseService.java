package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.AdjustmentService;
import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.FeePolicyVersionConflictException;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SettlementItemLine;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 영업일 마감 운영 명령과 조회(설계 5.9). 요청 검증은 명령의 트랜잭션을 열기 전에 끝낸다. */
@Service
public class OpsSettlementCloseService {

    /** settlement_policy_version.version 컬럼 길이. */
    private static final int MAX_VERSION_LENGTH = 32;
    /** settlement_fee_rule.fee_rate의 소수 자릿수. */
    private static final int RATE_SCALE = 6;
    /** settlement_adjustment.adjustment_ref 컬럼 길이. */
    private static final int MAX_ADJUSTMENT_REF_LENGTH = 64;
    /** settlement_item_line.external_acquisition_id 컬럼 길이. */
    private static final int MAX_ACQUISITION_ID_LENGTH = 64;

    private final OpsSettlementCloseTransaction transaction;
    private final FeePolicyReader feePolicies;
    private final OpsSettlementService settlementService;
    private final Set<String> settlementProviders;
    private final SettlementAdjustmentRepository adjustments;
    private final SettlementItemRepository items;
    private final SettlementItemLineRepository lines;
    private final SettlementRunRepository runs;

    public OpsSettlementCloseService(OpsSettlementCloseTransaction transaction, FeePolicyReader feePolicies,
            OpsSettlementService settlementService, Set<String> settlementProviders,
            SettlementAdjustmentRepository adjustments, SettlementItemRepository items,
            SettlementItemLineRepository lines, SettlementRunRepository runs) {
        this.transaction = transaction;
        this.feePolicies = feePolicies;
        this.settlementService = settlementService;
        this.settlementProviders = settlementProviders;
        this.adjustments = adjustments;
        this.items = items;
        this.lines = lines;
        this.runs = runs;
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
        if (adjustmentRef != null) {
            requireLength(adjustmentRef, MAX_ADJUSTMENT_REF_LENGTH);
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

    /** @param created 이번에 기록했으면 true. 같은 내용의 재전송이면 false */
    public record AdjustmentRecording(boolean created, AdjustmentView adjustment) {
    }

    public AdjustmentRecording recordAdjustment(String adjustmentRef, String provider, String payoutGroupId,
            String externalAcquisitionId, Long amount, String reason, String operatorId) {
        if (adjustmentRef == null || adjustmentRef.isBlank()) {
            throw invalid();
        }
        requireLength(adjustmentRef, MAX_ADJUSTMENT_REF_LENGTH);
        requireGroupKey(provider, payoutGroupId);
        if (externalAcquisitionId != null) {
            requireLength(externalAcquisitionId, MAX_ACQUISITION_ID_LENGTH);
        }
        if (amount == null || amount == 0) {
            throw invalid();
        }
        OpsSettlementService.requireReason(reason);
        AdjustmentService.Recorded recorded = transaction.recordAdjustment(new AdjustmentService.Command(
                adjustmentRef, provider, payoutGroupId, externalAcquisitionId, amount, reason), operatorId);
        return new AdjustmentRecording(recorded.created(),
                toAdjustmentViews(List.of(recorded.adjustment())).getFirst());
    }

    /** 두 조건은 함께 주거나 함께 생략한다. 마감되지 않은 그룹은 빈 목록이다. */
    @Transactional(readOnly = true)
    public AdjustmentView.Listing adjustments(String provider, String payoutGroupId, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size);
        Page<SettlementAdjustment> found;
        if (provider == null && payoutGroupId == null) {
            found = adjustments.findAllByOrderByIdDesc(pageable);
        } else {
            requireGroupKey(provider, payoutGroupId);
            found = items.findClosedGroupItem(provider, payoutGroupId)
                    .map(item -> adjustments.findByTargetItemIdOrderByIdDesc(item.id(), pageable))
                    .orElseGet(() -> Page.empty(pageable));
        }
        return new AdjustmentView.Listing(toAdjustmentViews(found.getContent()), page, size,
                found.getTotalElements());
    }

    /** 대상 항목과 행은 한 번에 읽고, 조정이 들어간 회차는 조정마다 찾는다. */
    private List<AdjustmentView> toAdjustmentViews(List<SettlementAdjustment> found) {
        Map<Long, SettlementItem> targets = items.findAllById(
                        found.stream().map(SettlementAdjustment::targetItemId).distinct().toList())
                .stream()
                .collect(Collectors.toMap(SettlementItem::id, Function.identity()));
        Map<Long, String> acquisitionIds = lines.findAllById(
                        found.stream().map(SettlementAdjustment::targetLineId).filter(Objects::nonNull).distinct()
                                .toList())
                .stream()
                .collect(Collectors.toMap(SettlementItemLine::id, SettlementItemLine::externalAcquisitionId));
        return found.stream()
                .map(adjustment -> {
                    SettlementItem target = targets.get(adjustment.targetItemId());
                    return new AdjustmentView(adjustment.id(), adjustment.adjustmentRef(), target.provider(),
                            target.payoutGroupId(),
                            adjustment.targetLineId() == null ? null : acquisitionIds.get(adjustment.targetLineId()),
                            adjustment.amount(), adjustment.reason(), adjustment.createdBy(), adjustment.createdAt(),
                            includedIn(adjustment.id()));
                })
                .toList();
    }

    private AdjustmentView.IncludedIn includedIn(long adjustmentId) {
        return items.findByAdjustmentId(adjustmentId)
                .map(item -> {
                    SettlementRun run = runs.findById(item.runId()).orElseThrow();
                    return new AdjustmentView.IncludedIn(run.id(), run.businessDate(), run.revision(),
                            run.status().name());
                })
                .orElse(null);
    }

    private void requireGroupKey(String provider, String payoutGroupId) {
        if (provider == null || !settlementProviders.contains(provider) || payoutGroupId == null) {
            throw invalid();
        }
        OpsSettlementService.requirePayoutGroupId(payoutGroupId);
    }

    /** 비어 있지 않고 DB 컬럼 길이(코드 포인트 수)를 넘지 않아야 한다. */
    private static void requireLength(String value, int maxLength) {
        if (value.isEmpty() || value.codePointCount(0, value.length()) > maxLength) {
            throw invalid();
        }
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
