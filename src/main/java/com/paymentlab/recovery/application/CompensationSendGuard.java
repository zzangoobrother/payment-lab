package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.AuthorizationReference;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 보상 취소 전송 직전 검증(짧은 TX, 설계 5.7). 취소는 되돌릴 수 없는 외부 명령이므로 Payment -> Leg -> Attempt -> 작업을
 * 잠그고 확인한 값으로만 요청을 만든다. 선점 정보는 대조에만 쓴다. 전송은 이 트랜잭션이 끝난 뒤 호출자가 한다.
 */
@Component
class CompensationSendGuard {

    private static final Set<PaymentStatus> OPEN_PAYMENT = Set.of(PaymentStatus.RECOVERING);
    private static final Set<LegStatus> OPEN_LEG = Set.of(LegStatus.CANCELING);

    private final RecoveryLocker locker;
    private final PaymentAttemptRepository attempts;

    CompensationSendGuard(RecoveryLocker locker, PaymentAttemptRepository attempts) {
        this.locker = locker;
        this.attempts = attempts;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SendPreparation prepare(ClaimedTask claimed) {
        RecoveryLocker.Locked locked = locker.lock(claimed);
        Optional<RecoveryGuard.Discard> discard = check(claimed, locked);
        if (discard.isPresent()) {
            return new SendPreparation.Rejected(discard.get());
        }
        PaymentAttempt attempt = locked.attempt();
        // UNKNOWN이면 이미 조회 경로의 대상이다. 다시 보내지 않는다
        if (attempt.status() != AttemptStatus.SENDING) {
            return new SendPreparation.Rejected(RecoveryGuard.Discard.failure(ApplyFailure.ATTEMPT_RESOLVED));
        }
        Optional<AuthorizationReference> reference = originalReference(claimed, locked);
        if (reference.isEmpty()) {
            return new SendPreparation.Rejected(RecoveryGuard.Discard.failure(ApplyFailure.REQUEST_MISMATCH));
        }
        return new SendPreparation.Ready(new CancellationRequest(attempt.provider(), attempt.merchantRequestId(),
                reference.get().extTxId(), attempt.amount(), attempt.createdAt()));
    }

    /** 전송 직전과 반영 시점에 함께 쓰는 검사: 선점, 작업 유형·operation, 활성 Attempt 소속, Payment·Leg 상태. */
    static Optional<RecoveryGuard.Discard> check(ClaimedTask claimed, RecoveryLocker.Locked locked) {
        Optional<RecoveryGuard.Discard> discard = RecoveryGuard.check(claimed, locked.payment(), locked.leg(),
                locked.attempt(), locked.task(), OPEN_PAYMENT, OPEN_LEG);
        if (discard.isPresent()) {
            return discard;
        }
        if (!RecoveryTask.SEND_COMPENSATION_CANCEL.equals(locked.task().taskType())
                || !"CANCEL".equals(locked.attempt().operation())) {
            return Optional.of(RecoveryGuard.Discard.failure(ApplyFailure.TASK_OPERATION_MISMATCH));
        }
        return Optional.empty();
    }

    /** 다시 읽은 원승인 참조. 거래 ID가 선점 때와 다르거나 결제사가 Attempt와 다르면 빈 값이다. */
    Optional<AuthorizationReference> originalReference(ClaimedTask claimed, RecoveryLocker.Locked locked) {
        return attempts.findAuthorizationReferenceByLegId(locked.leg().id())
                .filter(reference -> reference.extTxId().equals(claimed.originalExtTxId())
                        && reference.provider().equals(locked.attempt().provider()));
    }
}
