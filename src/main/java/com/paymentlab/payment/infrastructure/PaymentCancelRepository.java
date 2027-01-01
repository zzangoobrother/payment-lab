package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.CancelStatus;
import com.paymentlab.payment.domain.PaymentCancel;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentCancelRepository extends JpaRepository<PaymentCancel, Long> {

    /** 카드 취소 시도의 취소 건. 시도당 하나다(uk_payment_cancel_attempt). */
    Optional<PaymentCancel> findByAttemptId(long attemptId);

    /** 결제의 해당 상태 취소 건 중 가장 나중 것. */
    Optional<PaymentCancel> findFirstByPaymentIdAndStatusInOrderByIdDesc(long paymentId,
            Collection<CancelStatus> statuses);
}
