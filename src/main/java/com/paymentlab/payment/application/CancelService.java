package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 카드 전액 취소 진입점. 이 클래스에는 트랜잭션이 없다.
 * TX1(준비) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영) 순서로 각각 별도 빈에 위임한다.
 * 상위 트랜잭션 안에서 호출되면 TX1·TX2가 거기에 합류하므로 NEVER로 막는다.
 */
@Service
public class CancelService {

    private static final Logger log = LoggerFactory.getLogger(CancelService.class);

    private final CancelPreparation preparation;
    private final CancelCompletion completion;
    private final PaymentGateway gateway;
    private final PaymentQuery query;

    public CancelService(CancelPreparation preparation, CancelCompletion completion, PaymentGateway gateway,
            PaymentQuery query) {
        this.preparation = preparation;
        this.completion = completion;
        this.gateway = gateway;
        this.query = query;
    }

    @Transactional(propagation = Propagation.NEVER)
    public CancelOutcome cancel(CancelCommand command) {
        PreparedCancel prepared = prepare(command);
        if (prepared.ownedByCaller()) {
            try {
                CancelResult result = gateway.cancel(prepared.request());
                completion.applyResult(prepared.cancelAttemptId(), result);
            } catch (RuntimeException e) {
                // TX1은 이미 커밋됐다. 결제는 CANCELING(취소 Attempt는 SENDING)으로 남으므로 500 대신 202로 응답하고,
                // 복구는 작업자가 맡는다. 예외 메시지는 요청 값을 담을 수 있어 타입만 남긴다
                log.error("취소 호출 또는 결과 반영 실패, 진행 중 상태로 응답합니다: paymentId={}, attemptId={}, exception={}{}",
                        prepared.paymentId(), prepared.cancelAttemptId(), e.getClass().getName(),
                        SqlFailureSummary.of(e));
            }
        }
        // 응답은 호출 결과가 아니라 지금의 결제 상태를 따른다(재생·동시 요청과 같은 규칙)
        PaymentView view = query.view(prepared.paymentId());
        return new CancelOutcome(view, kindOf(view.status()));
    }

    private PreparedCancel prepare(CancelCommand command) {
        try {
            return preparation.prepare(command);
        } catch (RuntimeException e) {
            if (!PaymentService.isIdempotencyConflict(e)) {
                throw e;
            }
            // 동시 요청이 먼저 커밋했다. 롤백된 TX1과 별개의 새 트랜잭션에서 먼저 처리된 취소를 조회한다
            try {
                return preparation.findExisting(command);
            } catch (NoSuchElementException missing) {
                throw e;
            }
        }
    }

    /** PAID는 취소가 이뤄지지 않았다는 뜻이다(이 키의 시도가 거절·미처리로 닫혔다). */
    private static CancelResultKind kindOf(PaymentStatus status) {
        return switch (status) {
            case CANCELED -> CancelResultKind.CANCELED;
            case CANCELING -> CancelResultKind.IN_PROGRESS;
            case PAID -> CancelResultKind.REJECTED;
            default -> throw new IllegalStateException("취소 요청 뒤에 있을 수 없는 결제 상태: " + status);
        };
    }
}
