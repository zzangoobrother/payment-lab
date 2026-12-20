package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.routing.RouteDecision;
import com.paymentlab.gateway.routing.Router;
import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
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
 * TX1. 결제를 만들고 Attempt를 SENDING으로 확보(claim)한다.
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
    private final Clock clock;

    public PaymentPreparation(OrderStubRepository orders, PaymentRepository payments, PaymentLegRepository legs,
            PaymentAttemptRepository attempts, IdempotencyRequestRepository idempotencyRequests,
            Router router, RecoveryScheduling recovery, Clock clock) {
        this.orders = orders;
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.idempotencyRequests = idempotencyRequests;
        this.router = router;
        this.recovery = recovery;
        this.clock = clock;
    }

    /**
     * 주문 행 잠금 → 멱등 조회 → 검증 → 활성 결제 검사 → 라우팅 → 저장 순서로 진행한다.
     * 이 순서가 동시 요청 직렬화의 근거이며, 재생·검증 오류가 결제사 없음(503)보다 먼저 판정된다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PreparedPayment prepareAndClaim(PayCommand command) {
        OrderStub order = orders.findForUpdate(command.channel(), command.orderRef())
                .orElseThrow(() -> new PaymentException(PaymentErrorCode.ORDER_NOT_FOUND,
                        "주문을 찾을 수 없습니다: " + command.orderRef()));

        String payloadHash = PayloadHasher.hash(command.orderRef(), command.channel(), command.legs(),
                command.cardGroup());
        var existing = findIdempotencyRow(command);
        if (existing.isPresent()) {
            return replay(existing.get(), payloadHash);
        }

        validatePhase1(command.legs(), order);
        rejectIfActivePaymentExists(order);

        // 정책 스냅샷은 여기서 한 번만 읽고, 버전과 후보 순서를 끝까지 들고 간다
        RouteDecision route = router.route(command.cardGroup(), command.channel());
        if (route.candidates().isEmpty()) {
            // 예외로 TX1이 롤백되므로 결제·멱등 행이 남지 않고, 같은 키로 다시 요청할 수 있다
            throw new PaymentException(PaymentErrorCode.PROVIDER_UNAVAILABLE, "사용 가능한 결제사가 없습니다");
        }

        Instant now = clock.instant();
        LegSpec spec = command.legs().getFirst();
        Payment payment = payments.save(Payment.start(command.orderRef(), command.channel(), order.memberId(),
                order.amount(), command.legs(), command.cardGroup(), now));
        PaymentLeg leg = legs.save(PaymentLeg.start(payment.id(), spec.method(), spec.amount()));
        String provider = route.candidates().getFirst();
        String merchantRequestId = UUID.randomUUID().toString();
        PaymentAttempt attempt = attempts.save(
                PaymentAttempt.authorizeSending(leg.id(), FIRST_ATTEMPT_NO, provider, merchantRequestId,
                        spec.amount(), route.policyVersion(), now));
        // 첫 조회는 SENDING lease가 끝나는 시각에 맞춘다. 요청 경로가 끝내지 못해도 작업이 남는다
        recovery.scheduleInquiry(attempt.id(), RecoveryScheduling.INQUIRE_AUTHORIZATION, attempt.leaseUntil(), now);
        leg.assignActiveAttempt(attempt.id());
        order.assignActivePayment(payment.id());
        idempotencyRequests.save(IdempotencyRequest.of(command.channel().name(), OPERATION_CREATE_PAYMENT,
                command.idempotencyKey(), payloadHash, payment.id(), now));
        // 유일 제약 위반을 커밋 전에, 이 메서드 안에서 드러내기 위해 flush한다
        idempotencyRequests.flush();

        return new PreparedPayment(payment.id(), true, attempt.id(),
                new AuthorizationRequest(provider, merchantRequestId, spec.amount(), command.authToken(),
                        attempt.createdAt()),
                route.policyVersion(), route.candidates().subList(1, route.candidates().size()));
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
                command.channel().name(), OPERATION_CREATE_PAYMENT, command.idempotencyKey());
    }

    private PreparedPayment replay(IdempotencyRequest row, String payloadHash) {
        if (!row.payloadHash().equals(payloadHash)) {
            throw new PaymentException(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "같은 멱등 키가 다른 요청 내용으로 사용되었습니다");
        }
        return PreparedPayment.replayOf(row.paymentId());
    }

    private void validatePhase1(List<LegSpec> specs, OrderStub order) {
        if (specs.size() != 1 || specs.getFirst().method() != PaymentMethod.CARD) {
            throw new PaymentException(PaymentErrorCode.UNSUPPORTED_PAYMENT_METHOD,
                    "현재는 CARD 단일 결제만 지원합니다");
        }
        Money total = Money.sum(specs.stream().map(LegSpec::amount).toList());
        if (!total.equals(order.amount())) {
            throw new PaymentException(PaymentErrorCode.AMOUNT_MISMATCH, "결제 금액이 주문 금액과 다릅니다");
        }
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
