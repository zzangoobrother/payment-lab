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
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.point.application.ConfirmResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Attempt 결과를 Leg·Payment·원장에 반영하는 공용 로직. TX2와 복구 작업자가 함께 쓴다.
 * 트랜잭션을 열지 않고 호출자의 트랜잭션에 참여해야 한다(없으면 상태를 바꾸기 전에 거부).
 * 호출자가 Payment -> Leg -> Attempt를 잠근 트랜잭션 안에서 부른다.
 * 최초 변경 전에 세 엔티티의 소속·활성 Attempt 일치만 확인하며, 상태(SENDING·PROCESSING)와
 * 작업자의 version·lease_owner 검사는 호출자 책임이다.
 * 복합결제면 카드 결과에 맞춰 POINT Leg도 같은 트랜잭션에서 확정·해제·복원한다(설계 5.3, 5.5).
 * 미확정, 우회, 취소 거절·미처리는 포인트를 건드리지 않는다.
 * 근거와 Attempt 상태의 짝은 여기서 고정한다: GATEWAY_DECLINED는 REJECTED, CONFIRMED_NOT_PROCESSED는 NOT_SENT.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class AttemptResultApplier {

    /** 승인 반영의 결과. COMPENSATING은 포인트를 확정할 수 없어 카드 승인을 되돌리는 경우다. */
    public enum ApproveOutcome {
        PAID, COMPENSATING
    }

    private final PaymentEntryRepository entries;
    private final PointLegSettlement pointLegs;

    public AttemptResultApplier(PaymentEntryRepository entries, PointLegSettlement pointLegs) {
        this.entries = entries;
        this.pointLegs = pointLegs;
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
        pointLegs.lockPointLeg(payment.id())
                .ifPresent(pointLeg -> ledgers.add(confirmPoint(payment, pointLeg, now)));
        payment.markPaid(ledgers, now);
        return ApproveOutcome.PAID;
    }

    private LegLedger confirmPoint(Payment payment, PaymentLeg pointLeg, Instant now) {
        if (pointLegs.confirm(payment, pointLeg, now) instanceof ConfirmResult.Blocked blocked) {
            // 보상 경로가 생기기 전까지는 반영 전체를 롤백해 결제를 미확정으로 남긴다
            throw new IllegalStateException("포인트 예약을 확정할 수 없습니다: paymentId=" + payment.id()
                    + ", reason=" + blocked.reason());
        }
        PaymentEntry use = entries.findByLegIdAndAction(pointLeg.id(), CardLedgerEvidence.AUTHORIZE).orElse(null);
        return new LegLedger(pointLeg, use, null);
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
