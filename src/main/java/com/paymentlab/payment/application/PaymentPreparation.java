package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.routing.RouteDecision;
import com.paymentlab.gateway.routing.Router;
import com.paymentlab.order.OrderOwner;
import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.payment.domain.LegLedger;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.point.application.ConfirmResult;
import com.paymentlab.point.application.InsufficientPointsException;
import com.paymentlab.point.application.PointReservationService;
import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.shared.idempotency.PayloadHasher;
import com.paymentlab.shared.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * TX1. 결제를 만들고 카드 Attempt를 SENDING으로 확보(claim)한다. 포인트 Leg가 있으면 같은 트랜잭션에서
 * 예약하고, 포인트 단독 결제는 확정까지 마쳐 PAID로 끝낸다.
 * PaymentService와 다른 빈이어야 프록시를 거쳐 트랜잭션 경계가 지켜진다.
 */
@Service
public class PaymentPreparation {

    static final String OPERATION_CREATE_PAYMENT = "CREATE_PAYMENT";

    private static final int FIRST_ATTEMPT_NO = 1;

    private final OrderStubRepository orders;
    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final IdempotencyRequestRepository idempotencyRequests;
    private final Router router;
    private final RecoveryScheduling recovery;
    private final PointReservationService points;
    private final PaymentEntryRepository entries;
    private final PointLegSettlement pointLegs;
    private final PayHooks hooks;
    private final QuoteRecorder quotes;
    private final PaymentEvents events;
    private final Clock clock;

    public PaymentPreparation(OrderStubRepository orders, PaymentRepository payments, PaymentLegRepository legs,
            PaymentAttemptRepository attempts, IdempotencyRequestRepository idempotencyRequests,
            Router router, RecoveryScheduling recovery, PointReservationService points,
            PaymentEntryRepository entries, PointLegSettlement pointLegs, PayHooks hooks,
            QuoteRecorder quotes, PaymentEvents events, Clock clock) {
        this.orders = orders;
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.idempotencyRequests = idempotencyRequests;
        this.router = router;
        this.recovery = recovery;
        this.points = points;
        this.entries = entries;
        this.pointLegs = pointLegs;
        this.hooks = hooks;
        this.quotes = quotes;
        this.events = events;
        this.clock = clock;
    }

    /**
     * 채널 검사 → 소유권 검사 → 주문 행 잠금 → 멱등 조회 → 검증 → 활성 결제 검사 → 라우팅 → 저장(금액 확정본 포함)
     * → 포인트 예약 순서로 진행한다.
     * 소유권은 잠금 없는 스칼라 조회로 판정해 남의 요청이 주인의 잠금을 기다리지 않게 하고, 잠금은 검사한 주문 ID로 건다.
     * 잠금 전에는 주문 엔티티를 읽지 않는다. 잠금 쿼리가 최초 로딩이어야 잠금 시점의 활성 결제를 읽는다.
     * 이 순서가 동시 요청 직렬화의 근거이며, 재생·검증 오류가 결제사 없음(503)보다 먼저 판정된다.
     * 품목 금액의 검증만 예외로, 확정본을 저장할 때 하므로 카드 결제에서는 503이 먼저다.
     * 예약은 라우팅 뒤에 둔다. 결제사가 없으면 포인트 행을 잠그지 않고 끝낸다.
     * authToken 유무만은 요청 형식 검사라서 주문 조회보다 먼저 판정한다.
     * 호출자의 거래가 아니면 없는 주문과 같은 오류를 낸다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PreparedPayment prepareAndClaim(PayCommand command) {
        requireAuthTokenForCard(command);
        Caller caller = command.caller();
        if (!caller.handles(command.channel())) {
            // 주문을 조회하지 않았으므로 대상 ID가 없다
            CallerLog.denied("PAY", caller, null);
            throw orderNotFound(command);
        }
        OrderOwner owner = orders.findOwner(command.channel(), command.orderRef())
                .orElseThrow(() -> orderNotFound(command));
        if (!caller.owns(owner.channel(), owner.memberId())) {
            CallerLog.denied("PAY", caller, owner.orderId());
            throw orderNotFound(command);
        }
        hooks.afterOwnershipCheck(owner.orderId());
        OrderStub order = orders.findForUpdateById(owner.orderId())
                .orElseThrow(() -> orderNotFound(command));

        String payloadHash = PayloadHasher.hash(command.orderRef(), command.channel(), command.legs(),
                command.cardGroup());
        var existing = findIdempotencyRow(command);
        if (existing.isPresent()) {
            return replay(existing.get(), payloadHash);
        }

        validateLegs(command.legs(), order);
        rejectIfActivePaymentExists(order);

        LegSpec card = legOf(command.legs(), PaymentMethod.CARD);
        LegSpec point = legOf(command.legs(), PaymentMethod.POINT);
        if (card == null) {
            return payWithPointsOnly(command, order, point, payloadHash);
        }

        // 정책 스냅샷은 여기서 한 번만 읽고, 버전과 후보 순서를 끝까지 들고 간다
        RouteDecision route = router.route(command.cardGroup(), command.channel());
        if (route.candidates().isEmpty()) {
            // 예외로 TX1이 롤백되므로 결제·멱등 행이 남지 않고, 같은 키로 다시 요청할 수 있다
            throw new PaymentException(PaymentErrorCode.PROVIDER_UNAVAILABLE, "사용 가능한 결제사가 없습니다");
        }

        Instant now = clock.instant();
        Payment payment = startPayment(command, order, now);
        // 품목 검증은 포인트 잠금을 잡기 전에 끝낸다
        quotes.record(payment, order, point == null ? Money.ZERO : point.amount(), now);
        // 요청의 Leg 순서와 무관하게 CARD Leg를 먼저 저장한다(잠금 순서: CARD Leg → POINT Leg → 포인트 행)
        PaymentLeg leg = legs.save(PaymentLeg.start(payment.id(), card.method(), card.amount()));
        if (point != null) {
            PaymentLeg pointLeg = legs.save(PaymentLeg.start(payment.id(), point.method(), point.amount()));
            reservePoints(pointLeg, order);
        }
        // 예약은 계정·Lot 잠금을 기다릴 수 있다. SENDING lease와 첫 조회 시각은 대기가 끝난 지금부터 센다
        Instant sendingAt = clock.instant();
        String provider = route.candidates().getFirst();
        String merchantRequestId = UUID.randomUUID().toString();
        PaymentAttempt attempt = attempts.save(
                PaymentAttempt.authorizeSending(leg.id(), FIRST_ATTEMPT_NO, provider, merchantRequestId,
                        card.amount(), route.policyVersion(), sendingAt));
        // 첫 조회는 SENDING lease가 끝나는 시각에 맞춘다. 요청 경로가 끝내지 못해도 작업이 남는다
        recovery.scheduleInquiry(attempt.id(), RecoveryScheduling.INQUIRE_AUTHORIZATION, attempt.leaseUntil(), sendingAt);
        leg.assignActiveAttempt(attempt.id());
        linkOrderAndSaveIdempotencyRow(command, order, payment, payloadHash, now);

        return new PreparedPayment(payment.id(), true, attempt.id(),
                new AuthorizationRequest(provider, merchantRequestId, card.amount(), command.authToken(),
                        attempt.createdAt(), command.channel()),
                route.policyVersion(), route.candidates().subList(1, route.candidates().size()));
    }

    /** 포인트 단독 결제. 라우팅·Attempt·복구 작업 없이 예약 → 확정 → PAID까지 이 트랜잭션에서 끝낸다. */
    private PreparedPayment payWithPointsOnly(PayCommand command, OrderStub order, LegSpec point,
            String payloadHash) {
        Instant now = clock.instant();
        Payment payment = startPayment(command, order, now);
        quotes.record(payment, order, point.amount(), now);
        PaymentLeg leg = legs.save(PaymentLeg.start(payment.id(), point.method(), point.amount()));
        reservePoints(leg, order);
        // 예약이 계정·Lot 잠금을 기다렸을 수 있다. 확정 시각이 예약 시각보다 앞서지 않게 다시 읽는다
        Instant confirmedAt = clock.instant();
        ConfirmResult confirmed = pointLegs.confirm(payment, leg, confirmedAt);
        if (confirmed instanceof ConfirmResult.Blocked blocked) {
            // 같은 트랜잭션에서 만든 예약이므로 확정할 수 없는 상황은 있을 수 없다
            throw new IllegalStateException("방금 만든 포인트 예약을 확정할 수 없습니다: paymentId=" + payment.id()
                    + ", reason=" + blocked.reason());
        }
        PaymentEntry entry = entries.findAuthorization(leg.id()).orElse(null);
        payment.markPaid(List.of(new LegLedger(leg, entry, null)), confirmedAt);
        events.paid(payment, confirmedAt);
        linkOrderAndSaveIdempotencyRow(command, order, payment, payloadHash, now);
        return PreparedPayment.completedLocally(payment.id());
    }

    private Payment startPayment(PayCommand command, OrderStub order, Instant now) {
        return payments.save(Payment.start(command.orderRef(), command.channel(), order.memberId(),
                order.amount(), command.legs(), command.cardGroup(), order.registrationId(), now));
    }

    /** 부족하면 예외로 TX1 전체가 롤백되어 결제·멱등 행이 남지 않고, 같은 키로 다시 요청할 수 있다. */
    private void reservePoints(PaymentLeg pointLeg, OrderStub order) {
        try {
            points.reserve(pointLeg.id(), order.memberId(), pointLeg.amount());
        } catch (InsufficientPointsException e) {
            throw new PaymentException(PaymentErrorCode.INSUFFICIENT_POINTS, e.getMessage());
        }
    }

    private void linkOrderAndSaveIdempotencyRow(PayCommand command, OrderStub order, Payment payment,
            String payloadHash, Instant now) {
        order.assignActivePayment(payment.id());
        idempotencyRequests.save(IdempotencyRequest.of(command.caller().idempotencyScope(), OPERATION_CREATE_PAYMENT,
                command.idempotencyKey(), payloadHash, payment.id(), now));
        // 유일 제약 위반을 커밋 전에, 이 메서드 안에서 드러내기 위해 flush한다
        idempotencyRequests.flush();
    }

    /** 멱등 키 충돌로 TX1이 롤백된 뒤, 새 트랜잭션에서 먼저 처리된 결제를 찾는다. 없으면 NoSuchElementException. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public PreparedPayment findExisting(PayCommand command) {
        IdempotencyRequest row = findIdempotencyRow(command).orElseThrow(
                () -> new NoSuchElementException("멱등 행이 없습니다: " + command.idempotencyKey()));
        return replay(row, PayloadHasher.hash(command.orderRef(), command.channel(), command.legs(),
                command.cardGroup()));
    }

    private Optional<IdempotencyRequest> findIdempotencyRow(PayCommand command) {
        return idempotencyRequests.findByClientScopeAndOperationAndIdemKey(
                command.caller().idempotencyScope(), OPERATION_CREATE_PAYMENT, command.idempotencyKey());
    }

    private PreparedPayment replay(IdempotencyRequest row, String payloadHash) {
        if (!row.payloadHash().equals(payloadHash)) {
            throw new PaymentException(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "같은 멱등 키가 다른 요청 내용으로 사용되었습니다");
        }
        return PreparedPayment.replayOf(row.paymentId());
    }

    private static PaymentException orderNotFound(PayCommand command) {
        return new PaymentException(PaymentErrorCode.ORDER_NOT_FOUND,
                "주문을 찾을 수 없습니다: " + command.orderRef());
    }

    private static void requireAuthTokenForCard(PayCommand command) {
        boolean hasCard = command.legs().stream().anyMatch(leg -> leg.method() == PaymentMethod.CARD);
        if (hasCard && (command.authToken() == null || command.authToken().isBlank())) {
            throw new PaymentException(PaymentErrorCode.INVALID_REQUEST, "CARD 결제에는 authToken이 필요합니다");
        }
    }

    /** 허용 조합은 {CARD}, {CARD, POINT}, {POINT}다. 수단이 겹치지 않으면 모두 여기에 해당한다. */
    private void validateLegs(List<LegSpec> specs, OrderStub order) {
        if (specs.isEmpty() || specs.stream().map(LegSpec::method).distinct().count() != specs.size()) {
            throw new PaymentException(PaymentErrorCode.UNSUPPORTED_PAYMENT_METHOD,
                    "CARD, CARD와 POINT, POINT 조합만 지원합니다");
        }
        Money total;
        try {
            total = Money.sum(specs.stream().map(LegSpec::amount).toList());
        } catch (ArithmeticException e) {
            throw new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, "Leg 금액 합계가 표현 범위를 넘습니다");
        }
        if (!total.equals(order.amount())) {
            throw new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, "결제 금액이 주문 금액과 다릅니다");
        }
    }

    /** 해당 수단의 Leg. 없으면 null. */
    private static LegSpec legOf(List<LegSpec> specs, PaymentMethod method) {
        return specs.stream().filter(spec -> spec.method() == method).findFirst().orElse(null);
    }

    private void rejectIfActivePaymentExists(OrderStub order) {
        Long activePaymentId = order.activePaymentId();
        if (activePaymentId == null) {
            return;
        }
        boolean failed = payments.findById(activePaymentId)
                .map(p -> p.status() == PaymentStatus.FAILED)
                .orElse(false);
        if (!failed) {
            throw new PaymentException(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT,
                    "이미 진행 중이거나 완료된 결제가 있습니다: " + activePaymentId);
        }
    }
}
