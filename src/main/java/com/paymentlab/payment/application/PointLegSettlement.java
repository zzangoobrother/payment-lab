package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.FailureEvidence;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.infrastructure.PaymentEntryRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.point.application.ConfirmResult;
import com.paymentlab.point.application.PointReservationService;
import com.paymentlab.point.application.ReleaseBlock;
import com.paymentlab.point.application.ReleaseResult;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * POINT Leg의 확정·해제·복원. 호출자의 트랜잭션에 참여한다.
 * 호출자가 결제 쪽 행(Payment, CARD Leg, Attempt, 복구 작업 중 그 경로가 쓰는 것)을 먼저 잠근 뒤에 부른다.
 * 잠금 순서는 POINT Leg → 예약 → 계정 → Lot이다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class PointLegSettlement {

    private static final Logger log = LoggerFactory.getLogger(PointLegSettlement.class);

    private final PaymentLegRepository legs;
    private final PaymentEntryRepository entries;
    private final PointReservationService points;

    public PointLegSettlement(PaymentLegRepository legs, PaymentEntryRepository entries,
            PointReservationService points) {
        this.legs = legs;
        this.entries = entries;
        this.points = points;
    }

    /** 결제의 POINT Leg를 잠근다. 카드 단독 결제면 빈 값이다. */
    public Optional<PaymentLeg> lockPointLeg(long paymentId) {
        return legs.findForUpdateByPaymentIdAndMethod(paymentId, PaymentMethod.POINT);
    }

    /** 예약을 확정하고 USE 원장과 Leg 승인을 남긴다. Blocked면 아무것도 바꾸지 않는다. */
    public ConfirmResult confirm(Payment payment, PaymentLeg pointLeg, Instant now) {
        ConfirmResult result = points.confirm(pointLeg.id(), payment.memberId(), pointLeg.amount(), now);
        if (result instanceof ConfirmResult.Confirmed) {
            // 유일 제약(source_ref) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
            entries.saveAndFlush(PaymentEntry.pointUsed(pointLeg.id(), pointLeg.amount(), now));
            pointLeg.approvePoint();
        }
        return result;
    }

    /** POINT Leg의 예약 ID. 예약이 없으면 빈 값이다. 운영 로그에서 이상 예약을 가리키는 데만 쓴다. */
    public Optional<Long> reservationId(PaymentLeg pointLeg) {
        return points.reservationId(pointLeg.id());
    }

    /**
     * 취소 건의 포인트 몫을 복원하고 취소 원장을 남긴다. Leg 전이는 호출자({@link CancelFinalizer})가 한다.
     * 복원할 수 없으면 예외로 호출자 트랜잭션 전체를 롤백한다. 승인 쪽 해제와 달리, 카드 취소만 기록되고 포인트가
     * 남는 상태를 만들지 않는다(결제는 CANCELING에 남아 복구가 다시 시도한다).
     * 이미 복원된 취소 건은 point 쪽이 RESTORE 원장을 확인한 경우에만 돌아오므로, 그때도 취소 원장을 남겨 상태를 맞춘다.
     */
    public void restore(Payment payment, PaymentLeg pointLeg, long cancelId, Money share, Instant now) {
        points.restore(pointLeg.id(), payment.memberId(), pointLeg.amount(), cancelId, share);
        // 유일 제약(source_ref, leg_id+action+cancel_key) 위반을 이 트랜잭션 안에서 드러내 전체를 롤백시킨다
        entries.saveAndFlush(PaymentEntry.pointRestored(pointLeg.id(), cancelId, share, now));
    }

    /**
     * 예약을 해제하고 Leg를 FAILED로 옮긴다. 예약을 안전하게 해제할 수 없어도 Leg는 실패 처리한다.
     * 포인트 손상 때문에 카드 결과 기록이 롤백되면 안 되기 때문이다.
     */
    public void release(Payment payment, PaymentLeg pointLeg, FailureEvidence evidence, Instant now) {
        ReleaseResult result = points.release(pointLeg.id(), payment.memberId(), pointLeg.amount(), now);
        if (result instanceof ReleaseResult.Skipped skipped) {
            warnReleaseSkippedAfterCommit(payment.id(), pointLeg.id(), skipped.reason());
        }
        pointLeg.fail(evidence);
    }

    /** 커밋이 확정된 뒤에만 남긴다. 롤백된 시도는 남기지 않고, 금액은 로그에 넣지 않는다. */
    private static void warnReleaseSkippedAfterCommit(long paymentId, long legId, ReleaseBlock reason) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.warn("카드 실패 반영 중 포인트 예약을 해제하지 못해 이상 예약으로 남깁니다: paymentId={}, legId={}, reason={}",
                        paymentId, legId, reason);
            }
        });
    }
}
