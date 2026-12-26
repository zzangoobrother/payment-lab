package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.application.AcquisitionFacts;
import com.paymentlab.settlement.application.AcquisitionRules;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupFacts;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.FeePolicy;
import com.paymentlab.settlement.domain.PayoutRecord;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.settlement.domain.SourceType;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 지급 그룹 하나의 값(설계 5.7 "그룹의 값")을 읽는다. 아무것도 쓰지 않는다. */
@Repository
public class PayoutGroupFactsReader {

    private final PayoutRecordRepository payouts;
    private final AcquisitionRecordRepository acquisitions;
    private final AcquisitionRequestRepository requests;
    private final DepositRecordRepository deposits;
    private final ImportFileRepository files;
    private final AcquisitionFactsReader acquisitionFacts;
    private final GroupPolicyResolver groupPolicies;
    private final SettlementProperties properties;

    public PayoutGroupFactsReader(PayoutRecordRepository payouts, AcquisitionRecordRepository acquisitions,
            AcquisitionRequestRepository requests, DepositRecordRepository deposits, ImportFileRepository files,
            AcquisitionFactsReader acquisitionFacts, GroupPolicyResolver groupPolicies,
            SettlementProperties properties) {
        this.payouts = payouts;
        this.acquisitions = acquisitions;
        this.requests = requests;
        this.deposits = deposits;
        this.files = files;
        this.acquisitionFacts = acquisitionFacts;
        this.groupPolicies = groupPolicies;
        this.properties = properties;
    }

    /** 그룹의 매입 영업일에 적용하는 정책으로 읽는다. 대사와 조회 API가 쓴다. */
    @Transactional(readOnly = true)
    public Optional<PayoutGroupDetail> detail(PayoutGroupKey key, LocalDate today) {
        return source(key).map(source -> assemble(key, today, source,
                groupPolicies.policyFor(key, source.acquisitionDate())));
    }

    /** 지급 예정도 없고 그 그룹을 가리키는 ACQUIRED 결과도 없으면 비어 있다. */
    @Transactional(readOnly = true)
    public Optional<PayoutGroupDetail> detail(PayoutGroupKey key, LocalDate today, FeePolicy policy) {
        return source(key).map(source -> assemble(key, today, source, policy));
    }

    private Optional<Source> source(PayoutGroupKey key) {
        PayoutRecord payout = payouts.findLoadedByKey(key.provider(), key.payoutGroupId()).orElse(null);
        List<AcquisitionRecord> results =
                acquisitions.findLoadedAcquiredByProviderAndPayoutGroupId(key.provider(), key.payoutGroupId());
        if (payout == null && results.isEmpty()) {
            return Optional.empty();
        }
        SortedSet<LocalDate> dates = Stream
                .concat(Stream.ofNullable(payout).map(PayoutRecord::businessDate),
                        results.stream().map(AcquisitionRecord::businessDate))
                .collect(Collectors.toCollection(TreeSet::new));
        return Optional.of(new Source(payout, results, dates));
    }

    private PayoutGroupDetail assemble(PayoutGroupKey key, LocalDate today, Source source, FeePolicy policy) {
        PayoutRecord payout = source.payout();
        List<AcquisitionRecord> results = source.results();
        SortedSet<LocalDate> dates = source.dates();
        List<Member> members = members(key.provider(), results, today);
        List<DepositRecord> received =
                deposits.findLoadedByPayoutRef(PayoutRef.of(key.provider(), key.payoutGroupId()));
        PayoutGroupFacts facts = new PayoutGroupFacts(key, view(payout), dates.first(),
                dates.stream().allMatch(date -> files
                        .findFirstLoadedId(SourceType.PAYOUTS, key.provider(), date).isPresent()),
                dates.stream().allMatch(date -> files.existsLoaded(SourceType.ACQUISITIONS, key.provider(), date,
                        Completeness.FINAL)),
                exactSum(members.stream().filter(Member::counted).map(PayoutGroupFactsReader::netOf)),
                policy.version(), policy.rateOf(key.provider()).orElse(null),
                exactSum(received.stream().map(deposit -> BigInteger.valueOf(deposit.amount().value()))),
                today, properties.pendingDueDays());
        return new PayoutGroupDetail(facts, payout, Collections.unmodifiableSortedSet(dates), members, received);
    }

    /** 저장된 지급 예정과 매입 결과, 그 매입 영업일들. */
    private record Source(PayoutRecord payout, List<AcquisitionRecord> results, SortedSet<LocalDate> dates) {

        /** 정책을 고를 매입 영업일. 지급 예정이 있으면 그 영업일, 없으면 가장 이른 매입 영업일이다. */
        LocalDate acquisitionDate() {
            return payout != null ? payout.businessDate() : dates.first();
        }
    }

    private List<Member> members(String provider, List<AcquisitionRecord> results, LocalDate today) {
        if (results.isEmpty()) {
            return List.of();
        }
        Map<String, AcquisitionRequest> matching = requests
                .findByRequestIdIn(results.stream().map(AcquisitionRecord::requestId).distinct().toList()).stream()
                .filter(request -> request.provider().equals(provider))
                .collect(Collectors.toMap(AcquisitionRequest::requestId, Function.identity()));
        return results.stream().map(result -> member(result, matching.get(result.requestId()), today)).toList();
    }

    /** 대응 청구가 있으면 그 원장의 매입 대사와 같은 입력으로 인정 결과인지 정한다. */
    private Member member(AcquisitionRecord result, AcquisitionRequest request, LocalDate today) {
        if (request == null) {
            return new Member(result.id(), result.externalAcquisitionId(), result.requestId(), result.kind().name(),
                    result.amount().value(), null, null, null, false, AcquisitionRules.Exclusion.NO_REQUEST);
        }
        AcquisitionFacts facts = acquisitionFacts.readAll(List.of(request.paymentEntryId()), today)
                .get(request.paymentEntryId());
        AcquisitionRules.Exclusion exclusion = AcquisitionRules.exclusionOf(facts, result.id()).orElse(null);
        return new Member(result.id(), result.externalAcquisitionId(), result.requestId(), result.kind().name(),
                result.amount().value(), request.paymentEntryId(), facts.paymentId(), request.amount().value(),
                exclusion == null, exclusion);
    }

    /** 순매입액은 결과 금액이 아니라 청구 금액으로 센다. 환불은 뺀다. */
    private static BigInteger netOf(Member member) {
        BigInteger amount = BigInteger.valueOf(member.requestAmount());
        return AcquisitionKind.REFUND.name().equals(member.kind()) ? amount.negate() : amount;
    }

    /** 전부 더한 뒤 범위를 본다. 최종 합이 long을 넘으면 null이다. */
    private static Long exactSum(Stream<BigInteger> amounts) {
        BigInteger sum = amounts.reduce(BigInteger.ZERO, BigInteger::add);
        return sum.bitLength() < Long.SIZE ? sum.longValue() : null;
    }

    private static PayoutGroupFacts.PayoutView view(PayoutRecord payout) {
        return payout == null ? null
                : new PayoutGroupFacts.PayoutView(payout.id(), payout.status(), payout.netAmount(),
                        payout.feeAmount().value(), payout.expectedDate());
    }
}
