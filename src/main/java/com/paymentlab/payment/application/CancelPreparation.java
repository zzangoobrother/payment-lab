package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.payment.domain.CancelPlanner;
import com.paymentlab.payment.domain.CancelPlanner.CancelPlan;
import com.paymentlab.payment.domain.CancelStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.domain.PaymentCancelItem;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentQuoteLine;
import com.paymentlab.payment.infrastructure.AuthorizationReference;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentCancelItemRepository;
import com.paymentlab.payment.infrastructure.PaymentCancelRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentOwner;
import com.paymentlab.payment.infrastructure.PaymentQuoteLineRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.shared.idempotency.PayloadHasher;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 취소 TX1. 멱등 행을 확인하고 Payment를 잠근 뒤 {@link CancelPlanner}로 판정하고, 새 취소면 Leg를 잠근 뒤 취소 건,
 * 취소 Attempt, 복구 작업을 만든다.
 * 카드 몫이 없으면(포인트 단독 결제 등) 결제사 호출이 없어 이 트랜잭션에서 확정까지 끝낸다.
 * CancelService와 다른 빈이어야 프록시를 거쳐 트랜잭션 경계가 지켜진다.
 */
@Service
public class CancelPreparation {

    static final String OPERATION_CANCEL_PAYMENT = "CANCEL_PAYMENT";

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final IdempotencyRequestRepository idempotencyRequests;
    private final RecoveryScheduling recovery;
    private final CancelHooks hooks;
    private final ProviderCircuits circuits;
    private final PaymentCancelRepository cancels;
    private final PaymentCancelItemRepository cancelItems;
    private final PaymentQuoteLineRepository quoteLines;
    private final CancelFinalizer finalizer;
    private final Clock clock;

    public CancelPreparation(PaymentRepository payments, PaymentLegRepository legs,
            PaymentAttemptRepository attempts, IdempotencyRequestRepository idempotencyRequests,
            RecoveryScheduling recovery, CancelHooks hooks, ProviderCircuits circuits,
            PaymentCancelRepository cancels, PaymentCancelItemRepository cancelItems,
            PaymentQuoteLineRepository quoteLines, CancelFinalizer finalizer, Clock clock) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.idempotencyRequests = idempotencyRequests;
        this.recovery = recovery;
        this.hooks = hooks;
        this.circuits = circuits;
        this.cancels = cancels;
        this.cancelItems = cancelItems;
        this.quoteLines = quoteLines;
        this.finalizer = finalizer;
        this.clock = clock;
    }

    /**
     * 소유자 스칼라 조회 → 소유권 검사 → 멱등 조회 → Payment·Leg 잠금 → 상태 판정 → 저장 순서로 진행한다.
     * 잠금 전에 Payment 엔티티를 읽지 않는다. 잠금 쿼리가 최초 로딩이어야 다른 TX가 그사이 커밋한 상태를 읽는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PreparedCancel prepare(CancelCommand command) {
        long paymentId = command.paymentId();
        PaymentOwner owner = payments.findOwnerById(paymentId).orElseThrow(() -> notFound(paymentId));
        requireOwner(command, owner);
        hooks.afterOwnerRead(paymentId);

        String payloadHash = payloadHashOf(command);
        Optional<IdempotencyRequest> existing = findIdempotencyRow(command);
        if (existing.isPresent()) {
            return replay(existing.get(), payloadHash);
        }

        hooks.afterIdempotencyMiss(paymentId);

        Payment payment = payments.findForUpdateById(paymentId).orElseThrow(() -> notFound(paymentId));
        Instant now = clock.instant();
        // 확정본, 취소 건, 품목은 Payment 잠금 아래에서만 바뀌므로 잠근 뒤에 읽는다
        List<PaymentQuoteLine> lines = quoteLines.findByPaymentId(paymentId);
        List<PaymentCancel> open = cancels.findByPaymentIdAndStatusInOrderByIdAsc(paymentId,
                List.of(CancelStatus.IN_PROGRESS, CancelStatus.COMPLETED));
        CancelPlan plan = CancelPlanner.plan(payment.status(), lines.stream().map(CancelPreparation::stateOf).toList(),
                statesOf(open), command.itemRefs());
        return switch (plan) {
            case CancelPlan.Start shares -> start(command, payment, payloadHash, !lines.isEmpty(), shares, now);
            case CancelPlan.Observe observe -> observed(command, payment, payloadHash, observe.cancelId(),
                    kindOf(open, observe.cancelId()), now);
            // 마지막으로 완료된 취소 건에 연결한다(취소 건이 없던 때의 취소면 null)
            case CancelPlan.AlreadyCanceled already -> observed(command, payment, payloadHash,
                    open.isEmpty() ? null : open.getLast().id(), CancelResultKind.CANCELED, now);
            case CancelPlan.Refuse refuse -> replayOrThrow(command, payloadHash,
                    new PaymentException(refuse.code(), "취소를 시작할 수 없습니다: paymentId=" + paymentId));
        };
    }

    /**
     * 새 시도를 만들지 않는다. 같은 키 재생이 같은 응답을 받도록 멱등 행만 남긴다.
     * 응답은 잠금을 쥔 지금의 상태로 정한다. 커밋 뒤에 다시 조회하면 첫 요청의 완료가 섞여 들어온다.
     */
    private PreparedCancel observed(CancelCommand command, Payment payment, String payloadHash, Long cancelId,
            CancelResultKind kind, Instant now) {
        saveIdempotencyRow(command, payloadHash, payment.id(), cancelId, now);
        return PreparedCancel.observed(payment.id(), lockedView(payment), kind);
    }

    /**
     * 거절을 던지기 직전에 같은 키를 다시 조회한다. 최초 멱등 조회 뒤 잠금을 기다리는 사이 같은 키의 다른 요청이
     * 끝나 행을 커밋했을 수 있고, 그때는 오류가 아니라 재생이어야 한다(READ_COMMITTED라 새 커밋이 보인다).
     */
    private PreparedCancel replayOrThrow(CancelCommand command, String payloadHash, PaymentException refusal) {
        Optional<IdempotencyRequest> committed = findIdempotencyRow(command);
        if (committed.isPresent()) {
            return replay(committed.get(), payloadHash);
        }
        throw refusal;
    }

    /** 관찰한 취소 건의 상태로 응답한다(설계 5.3). */
    private static CancelResultKind kindOf(List<PaymentCancel> found, long cancelId) {
        CancelStatus status = found.stream().filter(cancel -> cancel.id() == cancelId).findFirst()
                .orElseThrow().status();
        return status == CancelStatus.COMPLETED ? CancelResultKind.CANCELED : CancelResultKind.IN_PROGRESS;
    }

    private static CancelPlanner.LineState stateOf(PaymentQuoteLine line) {
        return new CancelPlanner.LineState(line.id(), line.itemRef(), line.cardAmount(), line.pointAmount());
    }

    private List<CancelPlanner.CancelState> statesOf(List<PaymentCancel> found) {
        Map<Long, List<PaymentCancelItem>> items = cancelItems
                .findByCancelIdIn(found.stream().map(PaymentCancel::id).toList()).stream()
                .collect(Collectors.groupingBy(PaymentCancelItem::cancelId));
        return found.stream()
                .map(cancel -> new CancelPlanner.CancelState(cancel.id(), cancel.status(),
                        items.getOrDefault(cancel.id(), List.of()).stream()
                                .map(PaymentCancelItem::quoteLineId)
                                .collect(Collectors.toSet())))
                .toList();
    }

    /** 멱등 키 충돌로 TX1이 롤백된 뒤, 새 트랜잭션에서 먼저 처리된 취소를 찾는다. 없으면 NoSuchElementException. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public PreparedCancel findExisting(CancelCommand command) {
        PaymentOwner owner = payments.findOwnerById(command.paymentId())
                .orElseThrow(() -> new NoSuchElementException("결제가 없습니다: " + command.paymentId()));
        requireOwner(command, owner);
        IdempotencyRequest row = findIdempotencyRow(command).orElseThrow(
                () -> new NoSuchElementException("멱등 행이 없습니다: " + command.idempotencyKey()));
        return replay(row, payloadHashOf(command));
    }

    /**
     * 판정한 몫으로 취소 건을 만든다. 카드 몫이 있으면 카드 취소를 시작하고 POINT Leg는 결과 반영 때 복원한다.
     * 카드 몫이 0이면(포인트 단독 결제 포함) 결제사 호출·회로 검사·Attempt·복구 작업 없이 이 트랜잭션에서
     * 확정까지 끝낸다.
     *
     * @param quoted 확정본이 있는 결제인지. 없으면 품목이 없어 몫을 Leg의 남은 금액으로 채운다
     */
    private PreparedCancel start(CancelCommand command, Payment payment, String payloadHash, boolean quoted,
            CancelPlan.Start shares, Instant now) {
        long paymentId = payment.id();
        // Payment 잠금을 쥔 채 읽는다. Leg 상태는 Payment 잠금 아래에서만 바뀐다
        List<PaymentLeg> paymentLegs = legs.findByPaymentIdOrderByIdAsc(paymentId);
        if (paymentLegs.isEmpty()) {
            throw new IllegalStateException("취소할 Leg가 없습니다: paymentId=" + paymentId);
        }
        // 허용 조합은 {CARD}, {CARD, POINT}, {POINT}다
        Optional<PaymentLeg> cardLeg = paymentLegs.stream()
                .filter(found -> found.method() == PaymentMethod.CARD)
                .findFirst()
                .map(found -> legs.findForUpdateById(found.id()).orElseThrow());
        // 결제사에 보내는 금액은 이 카드 몫 하나다. 시도, 취소 건, 결제사 요청이 모두 이 값을 쓴다
        Money cardShare = quoted ? shares.cardAmount()
                : cardLeg.map(CancelPreparation::remaining).orElse(Money.ZERO);
        Money pointShare = quoted ? shares.pointAmount() : paymentLegs.stream()
                .filter(found -> found.method() == PaymentMethod.POINT)
                .findFirst()
                .map(CancelPreparation::remaining)
                .orElse(Money.ZERO);
        if (!cardShare.isPositive()) {
            PaymentCancel cancel = saveCancel(paymentId, cardShare, pointShare, null, shares.lineIds(), now);
            payment.startCancel(now);
            finalizer.complete(payment, cancel, cardLeg.orElse(null), null, now);
            saveIdempotencyRow(command, payloadHash, paymentId, cancel.id(), now);
            return PreparedCancel.completedLocally(paymentId, cancel.id());
        }
        PaymentLeg leg = cardLeg.orElseThrow();

        long legId = leg.id();
        AuthorizationReference reference = attempts.findAuthorizationReferenceByLegId(legId)
                .orElseThrow(() -> new IllegalStateException("승인 원장이 없습니다: legId=" + legId));
        // 원거래 결제사는 승인 원장으로 정한다. 활성 시도는 확정 미처리된 취소 시도를 가리킬 수 있어 쓰지 않는다.
        // 설정에서 빠진 결제사이거나 회로가 열려 있으면 취소 시도와 멱등 행을 만들기 전에 거절해 TX1을 롤백한다
        // (같은 키로 나중에 재요청 가능). 설정에서 빠진 결제사는 다른 결제사로 대체하지 않는다
        if (!circuits.isConfigured(reference.provider()) || circuits.isOpen(reference.provider())) {
            return replayOrThrow(command, payloadHash, new PaymentException(PaymentErrorCode.PROVIDER_UNAVAILABLE,
                    "원거래 결제사를 일시적으로 사용할 수 없습니다: " + reference.provider()));
        }
        int attemptNo = attempts.maxAttemptNo(legId, "CANCEL") + 1;
        String merchantRequestId = UUID.randomUUID().toString();
        PaymentAttempt attempt = attempts.save(
                PaymentAttempt.cancelSending(legId, attemptNo, reference.provider(), merchantRequestId, cardShare, now));
        PaymentCancel cancel = saveCancel(paymentId, cardShare, pointShare, attempt.id(), shares.lineIds(),
                now);
        leg.startCancel(attempt.id());
        payment.startCancel(now);
        // 첫 조회는 SENDING lease가 끝나는 시각에 맞춘다. 요청 경로가 끝내지 못해도 작업이 남는다
        recovery.scheduleInquiry(attempt.id(), RecoveryScheduling.INQUIRE_CANCELLATION, attempt.leaseUntil(), now);
        saveIdempotencyRow(command, payloadHash, paymentId, cancel.id(), now);

        return PreparedCancel.started(paymentId, cancel.id(), attempt.id(),
                new CancellationRequest(reference.provider(), merchantRequestId, reference.extTxId(), cardShare,
                        attempt.createdAt()));
    }

    private static Money remaining(PaymentLeg leg) {
        return leg.amount().minus(leg.canceledAmount());
    }

    /** 취소 건과 이번 대상 품목을 저장한다. 확정본이 없으면 품목이 없다. */
    private PaymentCancel saveCancel(long paymentId, Money cardShare, Money pointShare, Long attemptId,
            List<Long> lineIds, Instant now) {
        PaymentCancel cancel = cancels.save(PaymentCancel.start(paymentId, cardShare, pointShare, attemptId, now));
        lineIds.forEach(lineId -> cancelItems.save(PaymentCancelItem.of(cancel.id(), lineId)));
        return cancel;
    }

    /** Payment 잠금을 쥔 채 잠근 Payment와 새로 읽은 Leg로 응답 본문을 만든다. */
    private PaymentView lockedView(Payment payment) {
        List<LegView> legViews = legs.findByPaymentIdOrderByIdAsc(payment.id()).stream()
                .map(leg -> new LegView(leg.method(), leg.amount(), leg.status(), leg.canceledAmount()))
                .toList();
        List<ItemView> items = ItemView.listOf(quoteLines.findByPaymentId(payment.id()),
                cancelItems.findCompletedLineIds(payment.id()));
        return PaymentView.of(payment.id(), payment.status(), payment.amount(), legViews, items, payment.updatedAt());
    }

    private void saveIdempotencyRow(CancelCommand command, String payloadHash, long paymentId, Long cancelId,
            Instant now) {
        idempotencyRequests.save(IdempotencyRequest.of(command.caller().idempotencyScope(), OPERATION_CANCEL_PAYMENT,
                command.idempotencyKey(), payloadHash, paymentId, cancelId, now));
        // 유일 제약 위반을 커밋 전에, 이 메서드 안에서 드러내기 위해 flush한다
        idempotencyRequests.flush();
    }

    private Optional<IdempotencyRequest> findIdempotencyRow(CancelCommand command) {
        return idempotencyRequests.findByClientScopeAndOperationAndIdemKey(
                command.caller().idempotencyScope(), OPERATION_CANCEL_PAYMENT, command.idempotencyKey());
    }

    private static String payloadHashOf(CancelCommand command) {
        return PayloadHasher.hashCancel(command.paymentId(), command.itemRefs());
    }

    private PreparedCancel replay(IdempotencyRequest row, String payloadHash) {
        if (!row.payloadHash().equals(payloadHash)) {
            throw new PaymentException(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "같은 멱등 키가 다른 요청 내용으로 사용되었습니다");
        }
        return PreparedCancel.replay(row.paymentId(), row.paymentCancelId());
    }

    /** 남의 결제는 없는 결제와 같은 오류다. 회원과 채널은 바뀌지 않으므로 잠근 뒤에 다시 검사하지 않는다. */
    private static void requireOwner(CancelCommand command, PaymentOwner owner) {
        if (!command.caller().owns(owner.channel(), owner.memberId())) {
            CallerLog.denied("CANCEL", command.caller(), command.paymentId());
            throw notFound(command.paymentId());
        }
    }

    private static PaymentException notFound(long paymentId) {
        return new PaymentException(PaymentErrorCode.PAYMENT_NOT_FOUND, "결제를 찾을 수 없습니다: " + paymentId);
    }
}
