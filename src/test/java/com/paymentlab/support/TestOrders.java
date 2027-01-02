package com.paymentlab.support;

import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.payment.domain.QuoteItem;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;

/** 테스트용 주문 생성 도우미. 회원을 밝히지 않으면 memberId는 1이다. */
@TestComponent
public class TestOrders {

    private static final long MEMBER_ID = 1L;

    private final OrderStubRepository orders;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    public TestOrders(OrderStubRepository orders, JdbcTemplate jdbcTemplate) {
        this.orders = orders;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 테스트 편의를 위해 long 금액을 받아 Money로 감싼 뒤 저장한다. */
    public OrderStub create(String orderRef, Channel channel, long amount) {
        return create(orderRef, channel, MEMBER_ID, amount);
    }

    /** 주문의 회원까지 지정해 만든다. */
    public OrderStub create(String orderRef, Channel channel, long memberId, long amount) {
        return orders.save(OrderStub.of(orderRef, channel, memberId, Money.won(amount), Instant.now()));
    }

    /** 품목이 있는 주문을 만든다. 주문 금액은 품목의 할인 후 합에서 쿠폰을 뺀 값이다. */
    public OrderStub createWithItems(String orderRef, Channel channel, long coupon, QuoteItem... items) {
        long amount = -coupon;
        for (QuoteItem item : items) {
            amount += item.listAmount().value() - item.productDiscount().value();
        }
        OrderStub order = orders.save(OrderStub.of(orderRef, channel, MEMBER_ID, Money.won(amount),
                Money.won(coupon), Instant.now()));
        for (QuoteItem item : items) {
            jdbcTemplate.update("INSERT INTO order_item (order_id, item_ref, list_amount, product_discount)"
                    + " VALUES (?, ?, ?, ?)", order.id(), item.itemRef(), item.listAmount().value(),
                    item.productDiscount().value());
        }
        return order;
    }

    /**
     * 이미 만든 주문을 주문 서비스가 등록한 주문으로 만들고 등록 식별자를 돌려준다.
     * 결제를 시작할 때 결제로 복사되므로 결제 전에 불러야 한다.
     */
    public String register(OrderStub order) {
        String registrationId = UUID.randomUUID().toString();
        jdbcTemplate.update("UPDATE orders SET registration_id = ? WHERE id = ?", registrationId, order.id());
        return registrationId;
    }
}
