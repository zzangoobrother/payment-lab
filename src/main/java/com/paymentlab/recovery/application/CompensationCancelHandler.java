package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 보상 취소 전송 작업(SEND_COMPENSATION_CANCEL) 처리기. 복구 작업 중 유일하게 결제사에 명령을 보낸다.
 * {@link CompensationSendGuard}를 통과한 요청만 보내며, 같은 Attempt의 재전송은 같은 요청 ID라 결제사에서 멱등이다.
 * 이미 승인된 돈을 돌려주는 방향이라 회로 상태는 보지 않는다.
 */
@Component
public class CompensationCancelHandler implements RecoveryHandler<CompensationSend> {

    private static final Logger log = LoggerFactory.getLogger(CompensationCancelHandler.class);

    private final CompensationSendGuard guard;
    private final PaymentGateway gateway;
    private final CompensationApplier applier;

    CompensationCancelHandler(CompensationSendGuard guard, PaymentGateway gateway, CompensationApplier applier) {
        this.guard = guard;
        this.gateway = gateway;
        this.applier = applier;
    }

    @Override
    public String taskType() {
        return RecoveryTask.SEND_COMPENSATION_CANCEL;
    }

    /** 검증 트랜잭션이 끝난 뒤에 전송한다. 결제사 호출 중에는 락을 쥐지 않는다. */
    @Override
    public CompensationSend inquire(ClaimedTask claimed) {
        return switch (guard.prepare(claimed)) {
            case SendPreparation.Rejected rejected -> new CompensationSend.Skipped(rejected.discard());
            case SendPreparation.Ready ready ->
                    new CompensationSend.Sent(gateway.cancel(ready.request()));
        };
    }

    /** 전송의 미확정은 까닭을 나누지 않는다. 뒤이은 취소 조회가 상태를 알려 준다(설계 5.2). */
    @Override
    public ProviderSignal signal(CompensationSend send) {
        return switch (send) {
            case CompensationSend.Skipped ignored -> ProviderSignal.NOT_CALLED;
            case CompensationSend.Sent sent -> sent.result() instanceof CancelResult.Unknown
                    ? ProviderSignal.UNCLEAR : ProviderSignal.ANSWERED;
        };
    }

    @Override
    public Optional<ApplyFailure> apply(ClaimedTask claimed, CompensationSend send) {
        return switch (send) {
            case CompensationSend.Skipped skipped -> {
                RecoveryGuard.logDiscard(log, claimed.taskId(), claimed.attemptId(), skipped.discard());
                yield skipped.discard().failure();
            }
            case CompensationSend.Sent sent -> applier.apply(claimed, sent);
        };
    }
}
