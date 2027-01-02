package com.paymentlab.outbox.application;

import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.payment.application.PaymentEvents;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.infrastructure.PaymentCancelItemRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 확정 사실을 확정과 같은 트랜잭션에 이벤트로 저장한다(설계 5.5). 보내는 설정과 상관없이, 주문 서비스가 등록한
 * 주문의 결제면 반드시 저장하고 저장이 실패하면 확정도 함께 롤백된다.
 * <p>
 * INSERT는 JPA를 거치지 않고 곧바로 실행한다. FK가 가리키는 payment와 payment_cancel 행은 IDENTITY 키라서
 * 저장한 시점에 이미 DB에 있고, 아직 flush되지 않은 상태 변경은 같은 트랜잭션의 커밋에서 함께 반영된다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentEventRecorder implements PaymentEvents {

    private final OutboxStore store;
    private final PaymentCancelItemRepository cancelItems;

    public PaymentEventRecorder(OutboxStore store, PaymentCancelItemRepository cancelItems) {
        this.store = store;
        this.cancelItems = cancelItems;
    }

    @Override
    public void paid(Payment payment, Instant now) {
        if (payment.orderRegistrationId() == null) {
            return;
        }
        String eventId = UUID.randomUUID().toString();
        // 결제 완료는 그 결제의 첫 이벤트다. 본문의 순번과 같은 1로 넣는다
        store.insert(new OutboxStore.NewEvent(eventId, payment.id(), 1, "PAYMENT_PAID", null,
                PaymentEventPayload.paid(eventId, payment, now), now));
    }

    @Override
    public void canceled(Payment payment, PaymentCancel cancel, Money canceledTotal, Instant now) {
        if (payment.orderRegistrationId() == null) {
            return;
        }
        // 호출자가 결제 행을 잠그고 있어 겹치지 않는다. 결제 완료 이벤트가 없으면 1이 되어 CHECK에 걸린다
        int sequence = store.lastSequence(payment.id()) + 1;
        String eventId = UUID.randomUUID().toString();
        store.insert(new OutboxStore.NewEvent(eventId, payment.id(), sequence, "PAYMENT_CANCELED", cancel.id(),
                PaymentEventPayload.canceled(eventId, sequence, payment, cancel, canceledTotal,
                        cancelItems.findItemRefs(cancel.id()), now),
                now));
    }
}
