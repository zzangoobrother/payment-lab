package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.AttemptStatus;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * TX2(승인·취소)가 공유하는 잠금과 검증. 호출자의 트랜잭션에 참여해야 한다.
 * 락 순서는 Payment → Leg → Attempt이고(작업 행은 호출자가 마지막에 잠근다),
 * 검사 순서는 소속 → operation → SENDING → Payment·Leg 상태 → 활성 Attempt → 작업 상태(DONE이면 중단)다.
 * 작업 상태에 따른 분기(DONE 중단)는 이 클래스 한 곳에서 판정한다. PARKED 처리는 RecoveryScheduling 구현이 맡는다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class AttemptLocker {

    private static final Logger log = LoggerFactory.getLogger(AttemptLocker.class);

    /** 잠근 엔티티 묶음. */
    public record Locked(Payment payment, PaymentLeg leg, PaymentAttempt attempt, InquiryTaskState taskState) {
    }

    private final PaymentRepository payments;
    private final PaymentLegRepository legs;
    private final PaymentAttemptRepository attempts;
    private final RecoveryScheduling recovery;

    public AttemptLocker(PaymentRepository payments, PaymentLegRepository legs, PaymentAttemptRepository attempts,
            RecoveryScheduling recovery) {
        this.payments = payments;
        this.legs = legs;
        this.attempts = attempts;
        this.recovery = recovery;
    }

    /**
     * Attempt가 SENDING이 아니면(이미 다른 경로가 처리) 경고만 남기고 빈 결과를 돌려준다.
     * 검사를 통과하면 이어서 조회 작업 행을 잠가(Payment -> Leg -> Attempt -> 작업) 상태를 판정한다. DONE이면 도메인 변경
     * 전에 빈 결과를 돌려주고(설계 5.3), PENDING·PARKED는 상태를 담아 돌려준다. 호출자의 이후 처리가 작업 상태에 따라 갈린다.
     * 소속·상태·활성 Attempt가 어긋나면 IllegalStateException으로 TX2 전체를 롤백시킨다.
     *
     * @param taskType 이 Attempt의 조회 작업 유형({@code RecoveryScheduling.INQUIRE_*})
     * @param operation 기대하는 Attempt operation(AUTHORIZE 또는 CANCEL)
     * @param label 로그·예외 문구 접두(승인은 "", 취소는 "취소 ")
     * @param resultType 로그에 남길 결과 종류(외부 응답 값은 남기지 않는다)
     */
    public Optional<Locked> lockAndVerify(long attemptId, String taskType, String operation, PaymentStatus expectedPayment,
            LegStatus expectedLeg, String label, String resultType) {
        // 엔티티를 영속성 컨텍스트에 올리지 않도록 상위 ID만 스칼라로 조회한다
        long legId = attempts.findLegIdById(attemptId)
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + attemptId));
        long paymentId = legs.findPaymentIdById(legId)
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + legId));

        // 락 순서: Payment -> Leg -> Attempt (PDF p.8)
        Payment payment = payments.findForUpdateById(paymentId).orElseThrow();
        PaymentLeg leg = legs.findForUpdateById(legId).orElseThrow();
        PaymentAttempt attempt = attempts.findForUpdateById(attemptId).orElseThrow();

        if (attempt.legId() != leg.id() || !leg.paymentId().equals(payment.id())) {
            throw inconsistent(label, "소속 관계 불일치", payment, leg, attempt);
        }
        if (!operation.equals(attempt.operation())) {
            throw inconsistent(label, operation + " Attempt가 아님", payment, leg, attempt);
        }
        if (attempt.status() != AttemptStatus.SENDING) {
            // 외부 응답 값(extTxId, declineCode, rejectCode)은 로그에 남기지 않는다
            log.warn("이미 처리된 {}Attempt라 결과를 무시합니다: paymentId={}, attemptId={}, attemptStatus={}, resultType={}",
                    label, paymentId, attemptId, attempt.status(), resultType);
            return Optional.empty();
        }
        if (payment.status() != expectedPayment || leg.status() != expectedLeg) {
            throw inconsistent(label, "Payment 또는 Leg가 " + expectedPayment + "이 아님", payment, leg, attempt);
        }
        if (!attempt.id().equals(leg.activeAttemptId())) {
            throw inconsistent(label, "활성 Attempt가 아님", payment, leg, attempt);
        }
        // 작업 행은 마지막 순서로 잠근다. 도메인 변경 전에 판정해야 DONE 작업에 늦게 온 결과가 상태·원장을 바꾸지 못한다
        InquiryTaskState taskState = recovery.lockInquiry(attemptId, taskType);
        if (taskState == InquiryTaskState.DONE) {
            log.warn("이미 완료된 작업의 {}결과라 무시합니다: paymentId={}, attemptId={}, resultType={}", label, paymentId,
                    attemptId, resultType);
            return Optional.empty();
        }
        return Optional.of(new Locked(payment, leg, attempt, taskState));
    }

    private IllegalStateException inconsistent(String label, String reason, Payment payment, PaymentLeg leg,
            PaymentAttempt attempt) {
        log.error("{}결과 반영 불가({}): paymentId={}, paymentStatus={}, legId={}, legStatus={}, "
                        + "activeAttemptId={}, attemptId={}, attemptStatus={}",
                label, reason, payment.id(), payment.status(), leg.id(), leg.status(), leg.activeAttemptId(),
                attempt.id(), attempt.status());
        return new IllegalStateException(label + "결과 반영 불가: " + reason + " (attemptId=" + attempt.id() + ")");
    }
}
