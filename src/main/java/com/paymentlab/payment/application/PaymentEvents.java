package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;

/**
 * 확정 사실을 밖에 알리는 통로. 호출자가 Payment를 잠근 트랜잭션에서, 상태를 확정한 직후에 부른다.
 * payment가 outbox를 직접 의존하지 않도록 인터페이스는 payment에 두고 구현은 outbox.application이 맡는다.
 */
public interface PaymentEvents {

    void paid(Payment payment, Instant now);

    /** @param canceledTotal 이번 취소까지 모든 Leg의 누적 취소액 */
    void canceled(Payment payment, PaymentCancel cancel, Money canceledTotal, Instant now);
}
