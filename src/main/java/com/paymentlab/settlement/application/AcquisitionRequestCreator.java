package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestWriter;
import com.paymentlab.settlement.infrastructure.CardLedgerReader;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 카드 원장마다 매입 청구를 만든다(설계 5.6 1단계). 결제사 하나가 트랜잭션 하나다. */
@Component
public class AcquisitionRequestCreator {

    private final CardLedgerReader ledger;
    private final AcquisitionRequestReader requests;
    private final AcquisitionRequestWriter writer;
    private final RunGuard guard;
    private final BusinessCalendar calendar;
    private final SettlementProperties properties;
    private final Clock clock;

    public AcquisitionRequestCreator(CardLedgerReader ledger, AcquisitionRequestReader requests,
            AcquisitionRequestWriter writer, RunGuard guard, BusinessCalendar calendar,
            SettlementProperties properties, Clock clock) {
        this.ledger = ledger;
        this.requests = requests;
        this.writer = writer;
        this.guard = guard;
        this.calendar = calendar;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 영업일 끝 이전에 생겼고 청구가 없는 원장이 대상이다. 앞선 실행이 놓친 원장도 이번 영업일로 만든다.
     * 건수는 created(CREATED로 만듦), netted(NETTED로 만듦), deferred(이번에 만들지 않은 취소 원장)에 더한다.
     */
    @Transactional
    public void create(String provider, LocalDate businessDate, RunContext run) {
        guard.requireOwned(run);
        Instant now = clock.instant();
        long created = 0;
        long netted = 0;
        long deferred = 0;
        // 이번 실행에서 만든 청구의 원장 ID → 상태
        Map<Long, AcquisitionRequestStatus> made = new HashMap<>();
        // 승인 원장이 먼저 오므로 취소 원장은 방금 만든 승인 청구도 본다
        for (List<CardEntry> batch : SqlBatches.split(
                ledger.findWithoutRequest(provider, calendar.endOf(businessDate)))) {
            LegFacts facts = read(batch, made);
            List<AcquisitionRequest> fresh = new ArrayList<>(batch.size());
            for (CardEntry entry : batch) {
                Optional<AcquisitionRequestStatus> initial = initialStatus(entry, facts, made);
                if (initial.isEmpty()) {
                    deferred++;
                    continue;
                }
                fresh.add(AcquisitionRequest.create(entry, kindOf(entry), initial.get(), properties.merchantId(),
                        businessDate, now));
                made.put(entry.entryId(), initial.get());
                if (initial.get() == AcquisitionRequestStatus.NETTED) {
                    netted++;
                } else {
                    created++;
                }
            }
            writer.insertAll(fresh);
        }
        run.counters().add("created", created);
        run.counters().add("netted", netted);
        run.counters().add("deferred", deferred);
        guard.saveProgress(run);
        // 원장이 많으면 트랜잭션이 lease보다 길 수 있다. 커밋 순간에 만료로 보이지 않게 한다
        guard.renewLease(run);
    }

    /**
     * 원장 한 묶음을 판정할 때 보는 사실.
     *
     * @param fullCancels           전액 취소된 Leg ID → 마지막 취소 원장 ID. 승인 원장의 Leg만 읽는다
     * @param authorizationEntryIds Leg ID → 승인 원장 ID. 취소 원장의 Leg만 읽는다
     * @param purchases             승인 원장 ID → 앞선 실행에서 저장한 청구. 이번 실행에서 만든 것은 made에 있다
     */
    private record LegFacts(Map<Long, Long> fullCancels, Map<Long, Long> authorizationEntryIds,
            Map<Long, AcquisitionRequestReader.Row> purchases) {
    }

    private LegFacts read(List<CardEntry> batch, Map<Long, AcquisitionRequestStatus> made) {
        List<Long> purchaseLegs = new ArrayList<>();
        List<Long> refundLegs = new ArrayList<>();
        for (CardEntry entry : batch) {
            (kindOf(entry) == AcquisitionKind.PURCHASE ? purchaseLegs : refundLegs).add(entry.legId());
        }
        Map<Long, Long> authorizationEntryIds = ledger.findAuthorizationEntryIds(refundLegs);
        return new LegFacts(ledger.findFullCancels(purchaseLegs), authorizationEntryIds,
                requests.byEntryIds(authorizationEntryIds.values().stream()
                        .filter(entryId -> !made.containsKey(entryId))
                        .toList()));
    }

    private static AcquisitionKind kindOf(CardEntry entry) {
        return switch (entry.action()) {
            case "AUTHORIZE" -> AcquisitionKind.PURCHASE;
            case "CANCEL" -> AcquisitionKind.REFUND;
            default -> throw new IllegalStateException("알 수 없는 원장 종류: " + entry.action());
        };
    }

    /** 만들 청구의 상태. 비어 있으면 승인 청구가 확정된 뒤의 실행에서 정한다. */
    private static Optional<AcquisitionRequestStatus> initialStatus(CardEntry entry, LegFacts facts,
            Map<Long, AcquisitionRequestStatus> made) {
        if (kindOf(entry) == AcquisitionKind.PURCHASE) {
            return Optional.of(facts.fullCancels().containsKey(entry.legId())
                    ? AcquisitionRequestStatus.NETTED : AcquisitionRequestStatus.CREATED);
        }
        Long authorizationEntryId = facts.authorizationEntryIds().get(entry.legId());
        if (authorizationEntryId == null) {
            throw new IllegalStateException("승인 원장이 없는 취소 원장입니다: entryId=" + entry.entryId());
        }
        return purchaseStatus(authorizationEntryId, facts, made).flatMap(purchase -> switch (purchase) {
            case NETTED, REJECTED -> Optional.of(AcquisitionRequestStatus.NETTED);
            case ACCEPTED -> Optional.of(AcquisitionRequestStatus.CREATED);
            case CREATED, UNKNOWN -> Optional.empty();
        });
    }

    /** 승인 청구의 상태. 승인 청구가 없으면 비어 있다. */
    private static Optional<AcquisitionRequestStatus> purchaseStatus(long authorizationEntryId, LegFacts facts,
            Map<Long, AcquisitionRequestStatus> made) {
        return Optional.ofNullable(made.get(authorizationEntryId))
                .or(() -> Optional.ofNullable(facts.purchases().get(authorizationEntryId))
                        .map(AcquisitionRequestReader.Row::status));
    }
}
