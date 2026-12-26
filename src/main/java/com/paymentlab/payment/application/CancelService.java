package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 전액 취소 진입점. 이 클래스에는 트랜잭션이 없다.
 * TX1(준비) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영) 순서로 각각 별도 빈에 위임한다.
 * 포인트 단독 결제는 TX1에서 취소가 끝난다.
 * 상위 트랜잭션 안에서 호출되면 TX1·TX2가 거기에 합류하므로 NEVER로 막는다.
 */
@Service
public class CancelService {

    private static final Logger log = LoggerFactory.getLogger(CancelService.class);

    private final CancelPreparation preparation;
    private final CancelCompletion completion;
    private final PaymentGateway gateway;
    private final PaymentQuery query;
    private final CancelHooks hooks;
    private final AttemptMetrics metrics;

    public CancelService(CancelPreparation preparation, CancelCompletion completion, PaymentGateway gateway,
            PaymentQuery query,
            CancelHooks hooks, AttemptMetrics metrics) {
        this.preparation = preparation;
        this.completion = completion;
        this.gateway = gateway;
        this.query = query;
        this.hooks = hooks;
        this.metrics = metrics;
    }

    @Transactional(propagation = Propagation.NEVER)
    public CancelOutcome cancel(CancelCommand command) {
        PreparedCancel prepared = IdempotentPrepare.run(() -> preparation.prepare(command),
                () -> preparation.findExisting(command));
        // 결제사 호출 전에 남겨야 호출 중에 죽거나 거절된 건에도 단말이 남는다
        CallerLog.posRequest("CANCEL", prepared.paymentId(), command.caller(), prepared.ownedByCaller());
        hooks.afterPrepare(prepared.paymentId());
        // TX2가 반영한 종류. 호출자 자신의 결과이므로 응답 직전에 다른 요청이 끼어들어도 바뀌지 않는다
        Optional<CancelResultKind> applied = Optional.empty();
        if (prepared.isCompletedLocally()) {
            applied = Optional.of(CancelResultKind.CANCELED);
        } else if (prepared.ownedByCaller()) {
            try {
                // 예외로 끝난 호출은 지연을 남기지 않는다
                long start = System.nanoTime();
                CancelResult result = gateway.cancel(prepared.request());
                metrics.called(prepared.request().provider(), command.caller().channel(), Operation.CANCEL,
                        Duration.ofNanos(System.nanoTime() - start));
                applied = completion.applyResult(prepared.cancelAttemptId(), result);
            } catch (RuntimeException e) {
                // TX1은 이미 커밋됐다. 결제는 CANCELING(취소 Attempt는 SENDING)으로 남으므로 500 대신 202로 응답하고,
                // 복구는 작업자가 맡는다. 예외 메시지는 요청 값을 담을 수 있어 타입만 남긴다
                log.error("취소 호출 또는 결과 반영 실패, 진행 중 상태로 응답합니다: paymentId={}, attemptId={}, exception={}{}",
                        prepared.paymentId(), prepared.cancelAttemptId(), e.getClass().getName(),
                        SqlFailureSummary.of(e));
            }
        }
        if (!prepared.ownedByCaller() && prepared.lockTimeKind() != null) {
            // 새 키가 진행·완료된 취소를 만났다: 잠금 시점의 본문과 종류를 그대로 돌려준다
            return new CancelOutcome(prepared.lockTimeView(), prepared.lockTimeKind());
        }
        PaymentView view = query.view(prepared.paymentId());
        // TX2가 반영하지 못했거나(예외·무시) 재생·진행 중 요청이면 지금의 결제 상태를 따른다
        return new CancelOutcome(view, applied.orElseGet(() -> kindOf(view.status())));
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
