package com.paymentlab.settlement.application;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.CardEntry;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.settlement.infrastructure.CardLedgerReader;
import java.time.Clock;
import java.util.Locale;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 매입 청구 한 건을 보낸다(설계 5.6 2단계). 전송 전 기록(TX-A), 트랜잭션 밖 전송, 결과 반영(TX-B)으로 나눈다.
 * 결과를 확정하지 못한 청구는 다음 실행이 같은 requestId로 다시 보낸다.
 */
@Component
public class AcquisitionSubmitter {

    /** 이번 호출이 결제사에 청구를 보냈는지와 응답을 받았는지. */
    public enum Delivery {
        /** 보내지 않았다(이미 확정, 상쇄). */
        NOT_SENT,
        /** 보냈고 응답을 받았다. 해석할 수 없는 응답도 포함한다. */
        RESPONDED,
        /** 보냈고 응답을 받지 못했다. */
        NO_RESPONSE
    }

    /** @param status 처리한 뒤의 청구 상태 */
    public record Submission(AcquisitionRequestStatus status, Delivery delivery) {
    }

    /** TX-A의 결과. 보낼 것이 없으면 submission이 null이고 status가 청구의 상태다. */
    private record Prepared(AcquisitionRequestStatus status, AcquisitionSubmission submission) {
    }

    private final AcquisitionRequestRepository requests;
    private final CardLedgerReader ledger;
    private final RunGuard guard;
    private final SettlementGateway gateway;
    private final SettlementHooks hooks;
    private final Clock clock;
    private final TransactionTemplate tx;

    public AcquisitionSubmitter(AcquisitionRequestRepository requests, CardLedgerReader ledger, RunGuard guard,
            SettlementGateway gateway, SettlementHooks hooks, Clock clock,
            PlatformTransactionManager transactionManager) {
        this.requests = requests;
        this.ledger = ledger;
        this.guard = guard;
        this.gateway = gateway;
        this.hooks = hooks;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * @return 처리한 뒤의 청구 상태와 전송 결과
     * @throws RunLostException 실행이 중단 처리돼 쓸 수 없을 때
     */
    @Transactional(propagation = Propagation.NEVER)
    public Submission submitOne(long requestRowId, RunContext run) {
        Prepared prepared = tx.execute(status -> prepare(requestRowId, run));
        if (prepared.submission() == null) {
            return new Submission(prepared.status(), Delivery.NOT_SENT);
        }
        hooks.afterSubmitCommitted(requestRowId);
        AcquisitionSubmitResult result = gateway.submit(prepared.submission());
        hooks.afterSubmitResponse(requestRowId);
        Delivery delivery = result instanceof AcquisitionSubmitResult.Unknown unknown && unknown.noResponse()
                ? Delivery.NO_RESPONSE : Delivery.RESPONDED;
        return new Submission(tx.execute(status -> apply(requestRowId, result, run)), delivery);
    }

    private Prepared prepare(long requestRowId, RunContext run) {
        guard.requireOwned(run);
        AcquisitionRequest request = requests.findByIdForUpdate(requestRowId).orElseThrow();
        if (request.status() != AcquisitionRequestStatus.CREATED
                && request.status() != AcquisitionRequestStatus.UNKNOWN) {
            return new Prepared(request.status(), null);
        }
        CardEntry entry = ledger.findEntry(request.paymentEntryId()).orElseThrow(() -> new IllegalStateException(
                "청구의 카드 원장이 없습니다: requestId=" + request.requestId()));
        boolean purchase = request.kind() == AcquisitionKind.PURCHASE;
        // 전액 취소만 상계한다. 부분 취소는 승인 원금으로 보내고 취소분은 환불로 청구한다.
        // 보낸 적 있는 청구는 결제사가 접수했을 수 있어 전액 취소가 생겼어도 다시 보낸다
        if (purchase && request.isUnsent() && ledger.isFullyCanceled(entry.legId())) {
            request.net(clock.instant());
            run.counters().add("netted", 1);
            guard.saveProgress(run);
            return new Prepared(request.status(), null);
        }
        request.markSubmitting(clock.instant());
        return new Prepared(request.status(), new AcquisitionSubmission(request.provider(), request.requestId(),
                request.kind().name(), purchase ? entry.extTxId() : entry.authorizationExtTxId(),
                purchase ? null : entry.extTxId(), request.amount().value(), request.merchantId(),
                request.businessDate()));
    }

    private AcquisitionRequestStatus apply(long requestRowId, AcquisitionSubmitResult result, RunContext run) {
        guard.requireOwned(run);
        AcquisitionRequest request = requests.findByIdForUpdate(requestRowId).orElseThrow();
        AcquisitionRequestStatus next = switch (result) {
            case AcquisitionSubmitResult.Accepted accepted -> AcquisitionRequestStatus.ACCEPTED;
            case AcquisitionSubmitResult.Rejected rejected -> AcquisitionRequestStatus.REJECTED;
            case AcquisitionSubmitResult.Unknown unknown -> AcquisitionRequestStatus.UNKNOWN;
        };
        String rejectCode = result instanceof AcquisitionSubmitResult.Rejected rejected
                ? rejected.rejectCode() : null;
        if (request.applyResult(next, rejectCode, clock.instant())) {
            run.counters().add(next.name().toLowerCase(Locale.ROOT), 1);
            guard.saveProgress(run);
        }
        return request.status();
    }
}
