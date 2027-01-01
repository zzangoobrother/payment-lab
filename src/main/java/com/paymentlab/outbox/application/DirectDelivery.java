package com.paymentlab.outbox.application;

import com.paymentlab.outbox.OutboxProperties;
import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.payment.application.PaymentEvents;
import com.paymentlab.payment.domain.CancelStatus;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.infrastructure.PaymentCancelItemRepository;
import com.paymentlab.payment.infrastructure.PaymentCancelRepository;
import com.paymentlab.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 비교용 직접 전송(설계 6.2). 확정 트랜잭션에서 본문을 만들고 커밋 직후에 한 번 보낸다.
 * 저장하지 않으므로 커밋과 전송 사이에 죽거나 전송이 실패하면 사라진다. 커밋 직후의 콜백은 아직 DB 커넥션을
 * 쥐고 있어 주문 서비스가 느리면 결제도 느려진다. 비교하려는 특성이므로 보완하지 않는다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class DirectDelivery implements PaymentEvents {

    private static final Logger log = LoggerFactory.getLogger(DirectDelivery.class);

    private final OutboxProperties properties;
    private final OrderEventClient client;
    private final PaymentCancelRepository cancels;
    private final PaymentCancelItemRepository cancelItems;
    private final EntityManager entityManager;

    public DirectDelivery(OutboxProperties properties, OrderEventClient client, PaymentCancelRepository cancels,
            PaymentCancelItemRepository cancelItems, EntityManager entityManager) {
        this.properties = properties;
        this.client = client;
        this.cancels = cancels;
        this.cancelItems = cancelItems;
        this.entityManager = entityManager;
    }

    @Override
    public void paid(Payment payment, Instant now) {
        if (!delivers(payment)) {
            return;
        }
        String eventId = UUID.randomUUID().toString();
        sendAfterCommit(eventId, payment.id(), PaymentEventPayload.paid(eventId, payment, now));
    }

    @Override
    public void canceled(Payment payment, PaymentCancel cancel, Money canceledTotal, Instant now) {
        if (!delivers(payment)) {
            return;
        }
        // 이번 취소의 완료가 아직 영속 객체에만 있을 수 있다
        entityManager.flush();
        int sequence = cancels
                .findByPaymentIdAndStatusInOrderByIdAsc(payment.id(), List.of(CancelStatus.COMPLETED))
                .size() + 1;
        String eventId = UUID.randomUUID().toString();
        sendAfterCommit(eventId, payment.id(), PaymentEventPayload.canceled(eventId, sequence, payment, cancel,
                canceledTotal, cancelItems.findItemRefs(cancel.id()), now));
    }

    private boolean delivers(Payment payment) {
        return properties.enabled() && payment.orderRegistrationId() != null;
    }

    private void sendAfterCommit(String eventId, long paymentId, String payload) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                OrderEventClient.SendResult result = client.send(payload);
                if (result.kind() == OrderEventClient.Kind.ACCEPTED) {
                    log.info("결제 이벤트 전송: eventId={}, paymentId={}, result={}", eventId, paymentId,
                            result.detail());
                } else {
                    log.warn("결제 이벤트 전송 실패: eventId={}, paymentId={}, result={}", eventId, paymentId,
                            result.detail());
                }
            }
        });
    }
}
