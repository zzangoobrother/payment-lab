package com.orderlab.order;

import com.orderlab.payment.PaymentRegistrationClient;
import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 주문을 저장하고 결제에 등록한다(설계 5.2).
 * 저장, 결제 호출, 등록 완료 갱신을 나누며 결제 호출은 트랜잭션 밖에서 한다.
 */
@Service
public class OrderService {

    public record PlaceResult(OrderView order, boolean created) {
    }

    private record Saved(OrderStore.StoredOrder order, boolean created) {
    }

    private final OrderStore store;
    private final PaymentRegistrationClient payment;
    private final TransactionTemplate transaction;

    OrderService(OrderStore store, PaymentRegistrationClient payment, PlatformTransactionManager transactionManager) {
        this.store = store;
        this.payment = payment;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public PlaceResult place(Channel channel, String orderRef, OrderContent content) {
        Saved saved = save(channel, orderRef, content);
        OrderStore.StoredOrder order = saved.order();
        if (order.view().registered()) {
            return new PlaceResult(order.view(), saved.created());
        }
        // 등록 API는 멱등이라 같은 주문의 요청이 겹쳐 두 번 불러도 된다
        switch (payment.register(channel, orderRef, content, order.registrationId())) {
            case REGISTERED -> transaction.executeWithoutResult(status ->
                    store.markRegistered(order.id(), Instant.now()));
            case REJECTED -> throw new ProblemException(Problems.Code.REGISTRATION_REJECTED);
            case UNKNOWN -> throw new ProblemException(Problems.Code.PAYMENT_REGISTRATION_PENDING);
        }
        return new PlaceResult(find(channel, orderRef).orElseThrow(), saved.created());
    }

    public Optional<OrderView> find(Channel channel, String orderRef) {
        // 주문과 품목을 같은 스냅샷에서 읽는다
        return transaction.execute(status -> store.find(channel, orderRef).map(OrderStore.StoredOrder::view));
    }

    private Saved save(Channel channel, String orderRef, OrderContent content) {
        try {
            return transaction.execute(status -> store.find(channel, orderRef)
                    .map(existing -> new Saved(requireSame(existing, content), false))
                    .orElseGet(() -> {
                        store.insert(channel, orderRef, UUID.randomUUID().toString(), content, Instant.now());
                        return new Saved(store.find(channel, orderRef).orElseThrow(), true);
                    }));
        } catch (DuplicateKeyException e) {
            // 동시에 만들다 진 쪽은 새 트랜잭션에서 이긴 쪽의 주문을 읽어 비교한다
            return transaction.execute(status -> store.find(channel, orderRef)
                    .map(existing -> new Saved(requireSame(existing, content), false))
                    .orElseThrow(() -> e));
        }
    }

    private static OrderStore.StoredOrder requireSame(OrderStore.StoredOrder existing, OrderContent content) {
        if (!existing.view().content().sameAs(content)) {
            throw new ProblemException(Problems.Code.ORDER_CONFLICT);
        }
        return existing;
    }
}
