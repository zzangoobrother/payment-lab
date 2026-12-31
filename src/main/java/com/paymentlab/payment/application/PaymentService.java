package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.logging.SqlFailureSummary;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 결제 요청 진입점. 이 클래스에는 트랜잭션이 없다.
 * TX1(준비) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영) 순서로 각각 별도 빈에 위임해,
 * 결제사 호출 중 DB 락·커넥션을 잡지 않는다. 포인트 단독 결제는 TX1에서 끝나 결제사 호출과 TX2가 없다.
 * 상위 트랜잭션 안에서 호출되면 TX1·TX2가 거기에 합류하므로 NEVER로 막는다.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentPreparation preparation;
    private final PaymentCompletion completion;
    private final PaymentGateway gateway;
    private final PaymentQuery query;
    private final ProviderCircuits circuits;
    private final AttemptMetrics metrics;

    public PaymentService(PaymentPreparation preparation, PaymentCompletion completion, PaymentGateway gateway,
            PaymentQuery query, ProviderCircuits circuits, AttemptMetrics metrics) {
        this.circuits = circuits;
        this.preparation = preparation;
        this.completion = completion;
        this.gateway = gateway;
        this.query = query;
        this.metrics = metrics;
    }

    @Transactional(propagation = Propagation.NEVER)
    public PayOutcome pay(PayCommand command) {
        PreparedPayment prepared = prepare(command);
        // 결제사 호출 전에 남겨야 호출 중에 죽거나 거절된 건에도 단말이 남는다
        CallerLog.posRequest("PAY", prepared.paymentId(), command.caller(), prepared.ownedByCaller());
        if (!prepared.ownedByCaller()) {
            return new PayOutcome(query.view(prepared.paymentId()), false);
        }
        if (prepared.attemptId() == null) {
            return new PayOutcome(query.view(prepared.paymentId()), true);
        }
        try {
            callWithFailover(prepared, command.caller().channel());
        } catch (RuntimeException e) {
            // TX1은 이미 커밋됐다. 결제는 비최종(PROCESSING/SENDING)으로 남으므로 500 대신 현재 상태를 202로 돌려주고,
            // 복구는 Phase 2가 맡는다. 예외 메시지는 요청 값을 담을 수 있어 타입만 남긴다.
            // 우회(TX2')가 실패한 경우에도 다음 결제사는 부르지 않는다
            log.error("결제사 호출 또는 결과 반영 실패, 비최종 상태로 응답합니다: paymentId={}, exception={}{}",
                    prepared.paymentId(), e.getClass().getName(), SqlFailureSummary.of(e));
        }
        return new PayOutcome(query.view(prepared.paymentId()), true);
    }

    /**
     * 결제사를 호출하고, 연결 전에 실패(NotSent)하면 남은 후보 중 지금 회로가 열려 있지 않은 다음 결제사로 우회한다.
     * 우회는 TX2'가 커밋된 뒤에만 다음 결제사를 부른다. 우회가 막히면(빈 결과) 호출을 멈추고 현재 상태로 응답한다.
     * 후보가 없으면 마지막 NotSent 결과로 결제를 FAILED로 확정한다.
     */
    private void callWithFailover(PreparedPayment prepared, Channel channel) {
        long attemptId = prepared.attemptId();
        AuthorizationRequest request = prepared.request();
        List<String> remaining = prepared.remainingProviders();
        int next = 0;
        while (true) {
            GatewayResult result = authorize(request, channel);
            if (result instanceof GatewayResult.NotSent notSent) {
                while (next < remaining.size() && circuits.isOpen(remaining.get(next))) {
                    next++;
                }
                if (next < remaining.size()) {
                    String nextProvider = remaining.get(next++);
                    Optional<FailoverStart> start = completion.failover(attemptId, notSent.reason(), nextProvider,
                            prepared.policyVersion());
                    if (start.isEmpty()) {
                        return;
                    }
                    attemptId = start.get().attemptId();
                    request = new AuthorizationRequest(nextProvider, start.get().merchantRequestId(),
                            request.amount(), request.authToken(), start.get().createdAt(), request.channel());
                    continue;
                }
            }
            completion.applyResult(attemptId, result);
            return;
        }
    }

    /**
     * 승인을 호출하고 채널별 지연을 남긴다. 회로·Bulkhead가 막아 부르지 않은 건은 남기지 않는다.
     * 예외로 끝난 호출은 실제로 불렀는지 알 수 없으므로 남기지 않고 그대로 던진다.
     */
    private GatewayResult authorize(AuthorizationRequest request, Channel channel) {
        long start = System.nanoTime();
        GatewayResult result = gateway.authorize(request);
        boolean blocked = result instanceof GatewayResult.NotSent notSent
                && (notSent.reason() == NotSentReason.CIRCUIT_OPEN || notSent.reason() == NotSentReason.BULKHEAD_FULL);
        if (!blocked) {
            metrics.called(request.provider(), channel, Operation.AUTHORIZE,
                    Duration.ofNanos(System.nanoTime() - start));
        }
        return result;
    }

    private PreparedPayment prepare(PayCommand command) {
        return IdempotentPrepare.run(() -> preparation.prepareAndClaim(command),
                () -> preparation.findExisting(command));
    }
}
