package com.paymentlab.support;

import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;

/** 테스트용 주문 생성 도우미. 회원을 밝히지 않으면 memberId는 1이다. */
@TestComponent
public class TestOrders {

    private static final long MEMBER_ID = 1L;

    private final OrderStubRepository orders;

    @Autowired
    public TestOrders(OrderStubRepository orders) {
        this.orders = orders;
    }

    /** 테스트 편의를 위해 long 금액을 받아 Money로 감싼 뒤 저장한다. */
    public OrderStub create(String orderRef, Channel channel, long amount) {
        return create(orderRef, channel, MEMBER_ID, amount);
    }

    /** 주문의 회원까지 지정해 만든다. */
    public OrderStub create(String orderRef, Channel channel, long memberId, long amount) {
        return orders.save(OrderStub.of(orderRef, channel, memberId, Money.won(amount), Instant.now()));
    }
}
