package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.PaymentGateway;
import java.util.NoSuchElementException;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 결제 요청 진입점. 이 클래스에는 트랜잭션이 없다.
 * TX1(준비) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영) 순서로 각각 별도 빈에 위임해,
 * 결제사 호출 중 DB 락·커넥션을 잡지 않는다.
 * 상위 트랜잭션 안에서 호출되면 TX1·TX2가 거기에 합류하므로 NEVER로 막는다.
 */
@Service
public class PaymentService {

    static final String IDEMPOTENCY_CONSTRAINT = "uk_idempotency_scope_operation_key";

    private final PaymentPreparation preparation;
    private final PaymentCompletion completion;
    private final PaymentGateway gateway;
    private final PaymentQuery query;

    public PaymentService(PaymentPreparation preparation, PaymentCompletion completion, PaymentGateway gateway,
            PaymentQuery query) {
        this.preparation = preparation;
        this.completion = completion;
        this.gateway = gateway;
        this.query = query;
    }

    @Transactional(propagation = Propagation.NEVER)
    public PayOutcome pay(PayCommand command) {
        PreparedPayment prepared = prepare(command);
        if (!prepared.ownedByCaller()) {
            return new PayOutcome(query.view(prepared.paymentId()), false);
        }
        GatewayResult result = gateway.authorize(prepared.request());
        completion.applyResult(prepared.attemptId(), result);
        return new PayOutcome(query.view(prepared.paymentId()), true);
    }

    private PreparedPayment prepare(PayCommand command) {
        try {
            return preparation.prepareAndClaim(command);
        } catch (RuntimeException e) {
            if (!isIdempotencyConflict(e)) {
                throw e;
            }
            // 동시 요청이 먼저 커밋했다. 롤백된 TX1과 별개의 새 트랜잭션에서 기존 결제를 조회한다
            try {
                return preparation.findExisting(command);
            } catch (NoSuchElementException missing) {
                throw e;
            }
        }
    }

    /** 원인 체인에서 Hibernate 제약 위반을 찾아 멱등 키 유일 제약일 때만 true. */
    private static boolean isIdempotencyConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException violation) {
                String name = violation.getConstraintName();
                return name != null
                        && (name.equals(IDEMPOTENCY_CONSTRAINT) || name.endsWith("." + IDEMPOTENCY_CONSTRAINT));
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
