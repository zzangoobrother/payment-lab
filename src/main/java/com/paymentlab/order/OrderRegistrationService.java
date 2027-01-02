package com.paymentlab.order;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 주문 서비스의 주문을 저장한다(Phase 6c 설계 5.2). 등록한 주문의 내용은 바꾸지 않는다.
 * 같은 번호의 동시 등록은 유일 제약이 하나만 남기고, 진 쪽은 새 트랜잭션에서 이긴 쪽의 주문을 읽어 비교한다.
 */
@Service
public class OrderRegistrationService {

    private static final int MYSQL_DUPLICATE_ENTRY = 1062;

    private final OrderStubRepository orders;
    private final OrderItemReader itemReader;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transaction;
    private final Clock clock;

    OrderRegistrationService(OrderStubRepository orders, OrderItemReader itemReader, JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.orders = orders;
        this.itemReader = itemReader;
        this.jdbcTemplate = jdbcTemplate;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * @return 새로 만들었으면 true, 같은 내용의 주문이 이미 있으면 false
     * @throws OrderRegistration.Rejected 같은 번호의 주문이나 같은 등록 식별자가 다른 내용으로 있으면 ORDER_CONFLICT
     */
    public boolean register(Channel channel, String orderRef, OrderRegistration registration) {
        try {
            return transaction.execute(status -> {
                Optional<OrderStub> existing = orders.findByChannelAndOrderRef(channel, orderRef);
                if (existing.isPresent()) {
                    requireSame(existing.get(), registration);
                    return false;
                }
                insert(channel, orderRef, registration);
                return true;
            });
        } catch (DataIntegrityViolationException e) {
            boolean sameNumber = violates(e, "uk_orders_channel_order_ref");
            boolean sameRegistration = violates(e, "uk_orders_registration");
            if (!sameNumber && !sameRegistration) {
                throw e;
            }
            return transaction.execute(status -> {
                Optional<OrderStub> winner = orders.findByChannelAndOrderRef(channel, orderRef);
                if (winner.isPresent()) {
                    requireSame(winner.get(), registration);
                    return false;
                }
                if (sameRegistration) {
                    // 등록 식별자를 다른 번호의 주문이 쓰고 있다. 다시 보내도 같으므로 거절이다
                    throw conflict();
                }
                throw e;
            });
        }
    }

    private void insert(Channel channel, String orderRef, OrderRegistration registration) {
        OrderStub order = orders.save(OrderStub.registered(orderRef, channel, registration.memberId(),
                Money.won(registration.amount()), Money.won(registration.couponDiscount()),
                registration.registrationId(), clock.instant()));
        jdbcTemplate.batchUpdate(
                "INSERT INTO order_item (order_id, item_ref, list_amount, product_discount) VALUES (?, ?, ?, ?)",
                registration.items().stream()
                        .map(item -> new Object[] {order.id(), item.itemRef(), item.listAmount(),
                                item.productDiscount()})
                        .toList());
    }

    private void requireSame(OrderStub existing, OrderRegistration registration) {
        // SQL로 넣은 주문은 등록 식별자가 없어 항상 다른 내용이다
        if (!Objects.equals(existing.registrationId(), registration.registrationId())) {
            throw conflict();
        }
        OrderRegistration stored = new OrderRegistration(existing.registrationId(), existing.memberId(),
                existing.amount().value(), existing.couponDiscount().value(),
                itemReader.findByOrderId(existing.id()).stream()
                        .map(item -> new OrderRegistration.Item(item.itemRef(), item.listAmount().value(),
                                item.productDiscount().value()))
                        .toList());
        if (!stored.sameAs(registration)) {
            throw conflict();
        }
    }

    /** 중복 값이 앞에 오므로 제약 이름은 메시지 끝에서만 본다. */
    private static boolean violates(Throwable error, String constraint) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql.getErrorCode() == MYSQL_DUPLICATE_ENTRY && sql.getMessage() != null
                        && sql.getMessage().endsWith("." + constraint + "'");
            }
        }
        return false;
    }

    private static OrderRegistration.Rejected conflict() {
        return new OrderRegistration.Rejected(OrderRegistration.Rejected.Reason.ORDER_CONFLICT);
    }
}
