package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.CancelEvidence;
import com.paymentlab.payment.domain.CardLedgerEvidence;
import com.paymentlab.payment.domain.FailureEvidence;
import com.paymentlab.payment.domain.LegLedger;
import com.paymentlab.payment.domain.NotSentReason;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.infrastructure.AuthorizationReference;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.point.application.ConfirmBlock;
import com.paymentlab.point.application.ConfirmResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Attempt 결과를 Leg·Payment·원장에 반영하는 공용 로직. TX2와 복구 작업자가 함께 쓴다.
 * 트랜잭션을 열지 않고 호출자의 트랜잭션에 참여해야 한다(없으면 상태를 바꾸기 전에 거부).
 * 호출자가 Payment -> Leg -> Attempt를 잠근 트랜잭션 안에서 부른다.
 * 최초 변경 전에 세 엔티티의 소속·활성 Attempt 일치만 확인하며, 상태(SENDING·PROCESSING)와
 * 작업자의 version·lease_owner 검사는 호출자 책임이다.
 * 복합결제면 카드 결과에 맞춰 POINT Leg도 같은 트랜잭션에서 확정·해제·복원한다(설계 5.3, 5.5).
 * 미확정, 우회, 취소 거절·미처리는 포인트를 건드리지 않는다.
 * 카드는 승인됐는데 포인트를 확정할 수 없으면 롤백하지 않고 보상 취소를 시작한다(설계 5.7). 이 경로는 포인트 행을 바꾸지 않는다.
 * 근거와 Attempt 상태의 짝은 여기서 고정한다: GATEWAY_DECLINED는 REJECTED, CONFIRMED_NOT_PROCESSED는 NOT_SENT.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@EnableConfigurationProperties(CompensationPolicy.class)
public class AttemptResultApplier {

    private static final Logger log = LoggerFactory.getLogger(AttemptResultApplier.class);

    /** 승인 반영의 결과. COMPENSATING은 포인트를 확정할 수 없어 카드 승인을 되돌리는 경우다. */
    public enum ApproveOutcome {
        PAID, COMPENSATING
    }

    private final PaymentEntryRepository entries;
    private final PointLegSettlement pointLegs;
    private final PaymentAttemptRepository attempts;
    private final RecoveryScheduling recovery;
    private final CompensationPolicy compensationPolicy;

    public AttemptResultApplier(PaymentEntryRepository entries, PointLegSettlement pointLegs,
            PaymentAttemptRepository attempts, RecoveryScheduling recovery, CompensationPolicy compensationPolicy) {
        this.entries = entries;
        this.pointLegs = pointLegs;
        this.attempts = attempts;
        this.recovery = recovery;
        this.compensationPolicy = compensationPolicy;
    }

    /** 확정 미처리로 닫은 보상 시도 뒤의 처리. */
    public sealed interface CompensationRetry {

        /** 새 보상 시도를 만들고 전송 작업을 예약했다. */
        record Scheduled(long attemptId) implements CompensationRetry {
        }

        /** 상한에 도달해 새 시도를 만들지 않았다. 호출자가 작업을 격리한다. */
        record Exhausted() implements CompensationRetry {
        }
    }

    public ApproveOutcome approve(Payment payment, PaymentLeg leg, PaymentAttempt attempt, String extTxId, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markSucceeded(extTxId, now);
        // 유일 제약(source_ref) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
        PaymentEntry entry = entries.saveAndFlush(PaymentEntry.authorized(attempt, now));
        leg.approve();
        CardLedgerEvidence.require(leg, attempt, entry, CardLedgerEvidence.AUTHORIZE);
        List<LegLedger> ledgers = new ArrayList<>();
        ledgers.add(new LegLedger(leg, entry, null));
        Optional<PaymentLeg> pointLeg = pointLegs.lockPointLeg(payment.id());
        if (pointLeg.isPresent()) {
            PaymentLeg point = pointLeg.get();
            if (pointLegs.confirm(payment, point, now) instanceof ConfirmResult.Blocked blocked) {
                compensate(payment, leg, point, blocked, now);
                return ApproveOutcome.COMPENSATING;
            }
            PaymentEntry use = entries.findByLegIdAndAction(point.id(), CardLedgerEvidence.AUTHORIZE).orElse(null);
            ledgers.add(new LegLedger(point, use, null));
        }
        payment.markPaid(ledgers, now);
        return ApproveOutcome.PAID;
    }

    /** 카드 승인 기록은 둔 채 POINT Leg만 실패시키고 보상 취소를 시작한다. 예약·계정·Lot·포인트 원장은 건드리지 않는다. */
    private void compensate(Payment payment, PaymentLeg cardLeg, PaymentLeg pointLeg, ConfirmResult.Blocked blocked,
            Instant now) {
        pointLeg.fail(FailureEvidence.POINT_CONFIRMATION_FAILED);
        payment.startRecovering(now);
        startCompensation(payment, cardLeg, now);
        warnCompensationAfterCommit(payment.id(), pointLeg.id(), pointLegs.reservationId(pointLeg).orElse(null),
                blocked.reason());
    }

    /** 커밋이 확정된 뒤에만 남긴다. 롤백된 시도는 남기지 않고, 금액은 로그에 넣지 않는다. */
    private static void warnCompensationAfterCommit(long paymentId, long legId, Long reservationId,
            ConfirmBlock reason) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("카드 승인 후 포인트 확정 불가, 보상 취소를 시작합니다: paymentId={}, legId={}, reservationId={}, reason={}",
                        paymentId, legId, reservationId, reason);
            }
        });
    }

    /**
     * 승인한 결제사로 보낼 보상 취소 시도를 SENDING으로 저장하고 CARD Leg의 활성 시도로 지정한 뒤, 즉시 실행할
     * 전송 작업을 예약한다. 결제사 호출은 하지 않는다.
     */
    void startCompensation(Payment payment, PaymentLeg cardLeg, Instant now) {
        PaymentAttempt attempt = saveCompensationAttempt(payment, cardLeg, now);
        cardLeg.startCancel(attempt.id());
        recovery.scheduleInquiry(attempt.id(), RecoveryScheduling.SEND_COMPENSATION_CANCEL, now, now);
    }

    private PaymentAttempt saveCompensationAttempt(Payment payment, PaymentLeg cardLeg, Instant now) {
        long legId = cardLeg.id();
        AuthorizationReference reference = attempts.findAuthorizationReferenceByLegId(legId)
                .orElseThrow(() -> new IllegalStateException(
                        "승인 원장이 없습니다: paymentId=" + payment.id() + ", legId=" + legId));
        int attemptNo = attempts.maxAttemptNo(legId, "CANCEL") + 1;
        return attempts.save(PaymentAttempt.cancelSending(legId, attemptNo, reference.provider(),
                UUID.randomUUID().toString(), cardLeg.amount(), now));
    }

    /**
     * 보상 취소 확정. 카드 CANCEL 원장을 기록하고 CARD Leg를 CANCELED, Payment를 FAILED(COMPENSATED)로 옮긴다.
     * 결제는 CANCELING이 아니라 RECOVERING이므로 {@link #cancel}을 쓰지 않으며, 포인트 행은 건드리지 않는다.
     */
    public void compensated(Payment payment, PaymentLeg cardLeg, PaymentAttempt attempt, String cancelExtTxId,
            Instant now) {
        requireConsistent(payment, cardLeg, attempt);
        attempt.markSucceeded(cancelExtTxId, now);
        // 유일 제약 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
        PaymentEntry entry = entries.saveAndFlush(PaymentEntry.canceled(attempt, now));
        cardLeg.markCanceled();
        CardLedgerEvidence.require(cardLeg, attempt, entry, CardLedgerEvidence.CANCEL);
        payment.markFailed(FailureEvidence.COMPENSATED, now);
    }

    /** 결제사가 보상 취소를 거절했다. 카드 승인은 남고 결제는 RECOVERING을 유지하며 다시 보내지 않는다. */
    public void compensationRejected(Payment payment, PaymentLeg cardLeg, PaymentAttempt attempt, Instant now) {
        requireConsistent(payment, cardLeg, attempt);
        attempt.markRejected(now);
        cardLeg.restoreApproved(CancelEvidence.GATEWAY_CANCEL_REJECTED);
    }

    /**
     * 보상 취소가 처리되지 않았음이 확정됐다. 시도를 NOT_SENT로 닫고, 상한 안이면 새 요청 ID의 시도를 만들어
     * 지연 뒤 전송하도록 예약한다. 새 시도는 이 경로(확정 미처리)에서만 만든다.
     */
    public CompensationRetry compensationNotProcessed(Payment payment, PaymentLeg cardLeg, PaymentAttempt attempt,
            Instant now) {
        requireConsistent(payment, cardLeg, attempt);
        attempt.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, now);
        if (attempts.countByLegIdAndOperation(cardLeg.id(), "CANCEL") >= compensationPolicy.maxAttempts()) {
            return new CompensationRetry.Exhausted();
        }
        PaymentAttempt next = saveCompensationAttempt(payment, cardLeg, now);
        cardLeg.switchActiveAttemptForCompensation(attempt, next);
        recovery.scheduleInquiry(next.id(), RecoveryScheduling.SEND_COMPENSATION_CANCEL,
                now.plus(compensationPolicy.delayBefore(next.attemptNo())), now);
        return new CompensationRetry.Scheduled(next.id());
    }

    public void decline(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markRejected(now);
        fail(payment, leg, FailureEvidence.GATEWAY_DECLINED, now);
    }

    /** 결제사에서 처리되지 않았음이 확정된 경우. LEGACY Attempt는 도메인이 상태 변경 전에 거부한다. */
    public void notSent(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, now);
        fail(payment, leg, FailureEvidence.CONFIRMED_NOT_PROCESSED, now);
    }

    /** 모든 경로가 결제사에 전달되지 못했다. 시도는 NOT_SENT(사유), Leg·Payment는 FAILED로 확정한다. */
    public void allRoutesNotSent(Payment payment, PaymentLeg leg, PaymentAttempt attempt, NotSentReason reason,
            Instant now) {
        requireRoutingReason(reason);
        requireConsistent(payment, leg, attempt);
        attempt.markNotSent(reason, now);
        fail(payment, leg, FailureEvidence.ALL_ROUTES_NOT_SENT, now);
    }

    /** 카드 Leg와 Payment를 실패시키고, POINT Leg가 있으면 같은 근거로 예약을 해제한다. */
    private void fail(Payment payment, PaymentLeg leg, FailureEvidence evidence, Instant now) {
        leg.fail(evidence);
        payment.markFailed(evidence, now);
        Optional<PaymentLeg> pointLeg = pointLegs.lockPointLeg(payment.id());
        pointLeg.ifPresent(found -> pointLegs.release(payment, found, evidence, now));
    }

    /**
     * 우회를 위해 시도만 NOT_SENT로 닫는다. Leg·Payment는 PROCESSING을 유지한다.
     * 확정 미처리는 우회 근거가 아니므로 거부한다.
     */
    public void closeForFailover(PaymentAttempt attempt, NotSentReason reason, Instant now) {
        requireRoutingReason(reason);
        attempt.markNotSent(reason, now);
    }

    /** 조회 확정 사유(CONFIRMED_NOT_PROCESSED)는 라우팅 경로에서 쓸 수 없다. */
    private static void requireRoutingReason(NotSentReason reason) {
        if (reason != NotSentReason.CONNECT_FAILED && reason != NotSentReason.CIRCUIT_OPEN
                && reason != NotSentReason.BULKHEAD_FULL) {
            throw new IllegalArgumentException("라우팅 미전송 사유가 아닙니다: " + reason);
        }
    }

    /** 아직 확정하지 못했다. SENDING이면 UNKNOWN으로 옮기고, 이미 UNKNOWN이면 다음 조회 시각만 다시 잡는다. */
    public void unresolved(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant nextCheckAt,
            Instant now) {
        requireConsistent(payment, leg, attempt);
        if (attempt.status() == AttemptStatus.SENDING) {
            attempt.markUnknown(now, nextCheckAt);
        } else {
            attempt.rescheduleCheck(now, nextCheckAt);
        }
        leg.markUnknown();
        payment.markUnknown(now);
    }

    /**
     * 취소 확정. 취소 Attempt를 SUCCEEDED로, 원장에 CANCEL을 기록하고 Leg·Payment를 CANCELED로 옮긴다.
     * POINT Leg가 있으면 같은 트랜잭션에서 포인트를 복원한다.
     */
    public void cancel(Payment payment, PaymentLeg leg, PaymentAttempt attempt, String cancelExtTxId, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markSucceeded(cancelExtTxId, now);
        // 유일 제약(source_ref, leg_id+action) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
        PaymentEntry entry = entries.saveAndFlush(PaymentEntry.canceled(attempt, now));
        leg.markCanceled();
        CardLedgerEvidence.require(leg, attempt, entry, CardLedgerEvidence.CANCEL);
        // 승인 원장이 없으면 Payment의 I-03 검사가 거부한다
        PaymentEntry authorization = entries.findByLegIdAndAction(leg.id(), CardLedgerEvidence.AUTHORIZE)
                .orElse(null);
        List<LegLedger> ledgers = new ArrayList<>();
        ledgers.add(new LegLedger(leg, authorization, entry));
        pointLegs.lockPointLeg(payment.id())
                .ifPresent(pointLeg -> ledgers.add(restorePoint(payment, pointLeg, now)));
        payment.markCanceled(ledgers, now);
    }

    private LegLedger restorePoint(Payment payment, PaymentLeg pointLeg, Instant now) {
        PaymentEntry use = entries.findByLegIdAndAction(pointLeg.id(), CardLedgerEvidence.AUTHORIZE).orElse(null);
        return new LegLedger(pointLeg, use, pointLegs.restore(payment, pointLeg, now));
    }

    /** 결제사가 취소를 거절했다. 결제는 PAID로 돌아간다. 활성 Attempt는 취소 Attempt 그대로 둔다. */
    public void cancelRejected(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markRejected(now);
        leg.restoreApproved(CancelEvidence.GATEWAY_CANCEL_REJECTED);
        payment.restorePaid(CancelEvidence.GATEWAY_CANCEL_REJECTED, now);
    }

    /**
     * 결제사가 취소 요청을 처리하지 않았음이 확정됐다(WINDOWED 기한 만료). 취소 Attempt는 NOT_SENT가 되고
     * 결제는 PAID로 돌아가 새 취소가 가능하다. LEGACY Attempt는 도메인이 상태 변경 전에 거부한다.
     */
    public void cancelNotProcessed(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant now) {
        requireConsistent(payment, leg, attempt);
        attempt.markNotSent(NotSentReason.CONFIRMED_NOT_PROCESSED, now);
        leg.restoreApproved(CancelEvidence.CONFIRMED_CANCEL_NOT_PROCESSED);
        payment.restorePaid(CancelEvidence.CONFIRMED_CANCEL_NOT_PROCESSED, now);
    }

    /** 취소 결과를 아직 확정하지 못했다. Attempt만 UNKNOWN으로 옮기고 Leg·Payment는 CANCELING을 유지한다. */
    public void cancelUnresolved(Payment payment, PaymentLeg leg, PaymentAttempt attempt, Instant nextCheckAt,
            Instant now) {
        requireConsistent(payment, leg, attempt);
        if (attempt.status() == AttemptStatus.SENDING) {
            attempt.markUnknown(now, nextCheckAt);
        } else {
            attempt.rescheduleCheck(now, nextCheckAt);
        }
    }

    /** 소속과 활성 Attempt가 맞는지 변경 전에 확인한다. 메시지에는 ID만 담는다. */
    private static void requireConsistent(Payment payment, PaymentLeg leg, PaymentAttempt attempt) {
        if (!leg.paymentId().equals(payment.id()) || attempt.legId() != leg.id()
                || !attempt.id().equals(leg.activeAttemptId())) {
            throw new IllegalStateException("결과 반영 불가: 소속 또는 활성 Attempt 불일치 (paymentId=" + payment.id()
                    + ", legId=" + leg.id() + ", attemptId=" + attempt.id() + ")");
        }
    }
}
