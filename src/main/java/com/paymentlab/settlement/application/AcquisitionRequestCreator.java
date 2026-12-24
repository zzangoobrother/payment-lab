package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.settlement.infrastructure.CardLedgerReader;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 카드 원장마다 매입 청구를 만든다(설계 5.6 1단계). 결제사 하나가 트랜잭션 하나다. */
@Component
public class AcquisitionRequestCreator {

    private final CardLedgerReader ledger;
    private final AcquisitionRequestRepository requests;
    private final RunGuard guard;
    private final BusinessCalendar calendar;
    private final SettlementProperties properties;
    private final Clock clock;

    public AcquisitionRequestCreator(CardLedgerReader ledger, AcquisitionRequestRepository requests, RunGuard guard,
            BusinessCalendar calendar, SettlementProperties properties, Clock clock) {
        this.ledger = ledger;
        this.requests = requests;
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
        // 승인 원장이 먼저 오므로 취소 원장은 방금 만든 승인 청구도 본다
        for (CardEntry entry : ledger.findWithoutRequest(provider, calendar.endOf(businessDate))) {
            Optional<AcquisitionRequestStatus> initial = initialStatus(entry);
            if (initial.isEmpty()) {
                deferred++;
                continue;
            }
            requests.save(AcquisitionRequest.create(entry, kindOf(entry), initial.get(), properties.merchantId(),
                    businessDate, now));
            if (initial.get() == AcquisitionRequestStatus.NETTED) {
                netted++;
            } else {
                created++;
            }
        }
        run.counters().add("created", created);
        run.counters().add("netted", netted);
        run.counters().add("deferred", deferred);
        guard.saveProgress(run);
    }

    private static AcquisitionKind kindOf(CardEntry entry) {
        return switch (entry.action()) {
            case "AUTHORIZE" -> AcquisitionKind.PURCHASE;
            case "CANCEL" -> AcquisitionKind.REFUND;
            default -> throw new IllegalStateException("알 수 없는 원장 종류: " + entry.action());
        };
    }

    /** 만들 청구의 상태. 비어 있으면 승인 청구가 확정된 뒤의 실행에서 정한다. */
    private Optional<AcquisitionRequestStatus> initialStatus(CardEntry entry) {
        if (kindOf(entry) == AcquisitionKind.PURCHASE) {
            return Optional.of(ledger.cancelEntryExists(entry.legId())
                    ? AcquisitionRequestStatus.NETTED : AcquisitionRequestStatus.CREATED);
        }
        long authorizationEntryId = ledger.findAuthorizationEntryId(entry.legId())
                .orElseThrow(() -> new IllegalStateException(
                        "승인 원장이 없는 취소 원장입니다: entryId=" + entry.entryId()));
        return requests.findByPaymentEntryId(authorizationEntryId).flatMap(purchase -> switch (purchase.status()) {
            case NETTED, REJECTED -> Optional.of(AcquisitionRequestStatus.NETTED);
            case ACCEPTED -> Optional.of(AcquisitionRequestStatus.CREATED);
            case CREATED, UNKNOWN -> Optional.empty();
        });
    }
}
