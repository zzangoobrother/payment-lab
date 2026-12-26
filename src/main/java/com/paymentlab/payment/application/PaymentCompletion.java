package com.paymentlab.payment.application;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.NotSentReason;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** TX2·TX2'. 결제사 응답을 Attempt·Leg·Payment·원장에 한 트랜잭션으로 반영한다. 잠금·검증은 {@link AttemptLocker}가 맡는다. */
@Service
public class PaymentCompletion {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletion.class);

    /** 첫 상태 조회 간격(PDF p.9). */
    static final Duration FIRST_CHECK_DELAY = Duration.ofSeconds(5);

    private final AttemptLocker locker;
    private final AttemptResultApplier applier;
    private final RecoveryScheduling recovery;
    private final PaymentAttemptRepository attempts;
    private final Clock clock;
    private final AttemptMetrics metrics;

    public PaymentCompletion(AttemptLocker locker, AttemptResultApplier applier, RecoveryScheduling recovery,
            PaymentAttemptRepository attempts, Clock clock, AttemptMetrics metrics) {
        this.locker = locker;
        this.applier = applier;
        this.recovery = recovery;
        this.attempts = attempts;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * TX2'. 연결 전 실패(NotSent)한 SENDING 시도를 닫고 같은 결제 안에서 다음 결제사로 새 시도를 만든다.
     * 이전 시도 종료·작업 완료·새 시도 저장·새 작업 예약·활성 시도 교체가 한 트랜잭션으로 커밋된 뒤에만 호출자가 다음 결제사를
     * 부른다. 우회는 PENDING이고 선점되지 않은 작업에서만 한다(선점 만료 시각과 같으면 선점 중으로 본다).
     * 이미 처리됐거나 PARKED·선점 중이면 아무것도 바꾸지 않고 빈 결과를 돌려주며, 복구가 조회로 정리한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<FailoverStart> failover(long attemptId, com.paymentlab.gateway.port.NotSentReason reason,
            String nextProvider, String policyVersion) {
        Optional<AttemptLocker.Locked> locked = locker.lockAndVerify(attemptId,
                RecoveryScheduling.INQUIRE_AUTHORIZATION, "AUTHORIZE",
                PaymentStatus.PROCESSING, LegStatus.PROCESSING, "", "NotSent");
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        Payment payment = locked.get().payment();
        PaymentLeg leg = locked.get().leg();
        PaymentAttempt previous = locked.get().attempt();

        Instant now = clock.instant();
        InquiryTaskLease lease = recovery.lockInquiryLease(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION);
        boolean claimed = lease.leaseUntil() != null && !lease.leaseUntil().isBefore(now);
        if (lease.state() != InquiryTaskState.PENDING || claimed) {
            log.warn("작업이 격리 또는 선점 중이라 우회하지 않습니다: paymentId={}, attemptId={}, taskState={}, claimed={}",
                    payment.id(), attemptId, lease.state(), claimed);
            return Optional.empty();
        }

        applier.closeForFailover(previous, toDomain(reason), now);
        metrics.initialNotSent(payment, previous, Operation.AUTHORIZE, toDomain(reason));
        recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);

        int attemptNo = attempts.maxAttemptNo(leg.id(), "AUTHORIZE") + 1;
        String merchantRequestId = UUID.randomUUID().toString();
        PaymentAttempt next = attempts.save(PaymentAttempt.authorizeSending(leg.id(), attemptNo, nextProvider,
                merchantRequestId, previous.amount(), policyVersion, now));
        recovery.scheduleInquiry(next.id(), RecoveryScheduling.INQUIRE_AUTHORIZATION, next.leaseUntil(), now);
        leg.switchActiveAttemptForFailover(previous, next);

        log.info("결제사 우회: paymentId={}, fromAttemptId={}, toAttemptId={}, fromProvider={}, toProvider={}, reason={}",
                payment.id(), previous.id(), next.id(), previous.provider(), nextProvider, reason);
        return Optional.of(new FailoverStart(next.id(), merchantRequestId, next.createdAt()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void applyResult(long attemptId, GatewayResult result) {
        Optional<AttemptLocker.Locked> locked = locker.lockAndVerify(attemptId,
                RecoveryScheduling.INQUIRE_AUTHORIZATION, "AUTHORIZE",
                PaymentStatus.PROCESSING, LegStatus.PROCESSING, "", result.getClass().getSimpleName());
        if (locked.isEmpty()) {
            return;
        }
        Payment payment = locked.get().payment();
        PaymentLeg leg = locked.get().leg();
        PaymentAttempt attempt = locked.get().attempt();

        Instant now = clock.instant();
        switch (result) {
            case GatewayResult.Approved approved -> {
                applier.approve(payment, leg, attempt, approved.extTxId(), now);
                metrics.initial(payment, attempt, Operation.AUTHORIZE, Result.APPROVED);
                recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Declined declined -> {
                applier.decline(payment, leg, attempt, now);
                metrics.initial(payment, attempt, Operation.AUTHORIZE, Result.DECLINED);
                recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.NotSent notSent -> {
                // 남은 후보가 없으므로 FAILED로 확정한다. 조회 작업도 같은 TX2에서 닫아 복구 대상에서 뺀다
                applier.allRoutesNotSent(payment, leg, attempt, toDomain(notSent.reason()), now);
                metrics.initialNotSent(payment, attempt, Operation.AUTHORIZE, toDomain(notSent.reason()));
                recovery.completeInquiry(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION, now);
            }
            case GatewayResult.Unknown unknown -> {
                // Attempt의 next_check_at과 작업의 next_run_at은 같은 값이어야 한다
                Instant nextCheckAt = now.plus(FIRST_CHECK_DELAY);
                applier.unresolved(payment, leg, attempt, nextCheckAt, now);
                metrics.initial(payment, attempt, Operation.AUTHORIZE, Result.UNKNOWN);
                recovery.scheduleInquiryAfterUnknown(attemptId, RecoveryScheduling.INQUIRE_AUTHORIZATION,
                        nextCheckAt, now);
            }
        }
    }

    /** 포트의 사유를 도메인 사유로 이름 기준 변환한다. */
    private static NotSentReason toDomain(com.paymentlab.gateway.port.NotSentReason reason) {
        return NotSentReason.valueOf(reason.name());
    }
}
